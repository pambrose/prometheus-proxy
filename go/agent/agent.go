// Package agent serves a Go program's metrics through a Prometheus Proxy, which lets Prometheus scrape a program it
// can't reach, such as one behind a firewall. The program needs no metrics port: the agent connects out to the proxy,
// which sends each scrape down the connection, and the agent answers it with an http.Handler, called in the program.
//
//	a, err := agent.New(agent.Config{
//		Name:    "orders",
//		Proxies: []string{"proxy.example.com:50051"},
//		Paths:   []agent.Path{{Path: "orders_metrics", Handler: promhttp.Handler()}},
//	})
//	if err != nil {
//		log.Fatal(err)
//	}
//	go a.Run(ctx)
//
// Prometheus then scrapes /orders_metrics on the proxy.
package agent

import (
	"cmp"
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"log/slog"
	"maps"
	"os"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/metadata"

	"github.com/pambrose/prometheus-proxy/go/internal/pb"
)

const (
	// The least time from one attempt to connect to the next.
	reconnectPause = 3 * time.Second
	// The most a call to the proxy may take, but for the streams.
	unaryDeadline = 30 * time.Second
	// How long the agent waits for gRPC to close a connection, which takes far less while the network works.
	closeTime = 100 * time.Millisecond
	// How long a failure that repeats is logged only at DEBUG after a warning of it.
	warningInterval = 10 * time.Minute
	// How many causes of one failure are worth a warning in that time, since each one's text could be new.
	maxWarnedCauses = 5
)

// Agent connects to a proxy, and answers the scrapes the proxy sends it with its paths' handlers.
type Agent struct {
	config      Config // With its defaults filled in
	hostName    string
	launchID    string
	endpoints   []string
	paths       []*servedPath
	network     network
	transport   credentials.TransportCredentials
	dialOptions []grpc.DialOption

	running   atomic.Bool
	connected atomic.Bool
	current   atomic.Int32 // The index of the endpoint it's connected to, or tries next
	// The endpoints whose proxies said their transport filter is off, for the next attempt. Only Run's goroutine uses it.
	filterOff map[string]bool

	mu     sync.Mutex
	warned map[warning]map[string]time.Time // When it last warned of each, by its cause, since Run began
}

// New returns an agent with the settings in config, or an error that names every one that can't work. It connects to
// nothing: Run does.
func New(config Config) (*Agent, error) {
	hostName, err := os.Hostname()
	if err != nil {
		hostName = "unknown"
	}
	if config.Name == "" {
		config.Name = "Unnamed-" + hostName
	}
	// Neither has to be UTF-8, which a message's strings do
	config.Name, hostName = strings.ToValidUTF8(config.Name, "?"), strings.ToValidUTF8(hostName, "?")
	config.ScrapeTimeout = cmp.Or(config.ScrapeTimeout, defaultScrapeTimeout)
	config.MaxConcurrentScrapes = cmp.Or(config.MaxConcurrentScrapes, defaultMaxConcurrentScrapes)
	config.Logger = cmp.Or(config.Logger, slog.Default())
	a := &Agent{
		config:      config,
		hostName:    hostName,
		launchID:    rand.Text(),
		transport:   transport(config),
		dialOptions: dialOptions(config),
		filterOff:   map[string]bool{},
	}
	if err := errors.Join(checkSettings(config), a.addEndpoints(config.Proxies), a.addPaths(config.Paths)); err != nil {
		return nil, fmt.Errorf("agent: %w", err)
	}
	if config.TLS == nil {
		a.warnOfPlaintext()
	}
	a.network = networkFrom(os.Getenv, a.endpoints, config.Logger)
	return a, nil
}

// warnOfPlaintext warns of an agent without TLS that sends a token, or whose settings read as if it had TLS.
func (a *Agent) warnOfPlaintext() {
	log := a.config.Logger
	if a.config.Token != "" {
		log.Warn("The agent has a token but not TLS, so anyone who can see its traffic can read the token")
	}
	for i, proxy := range a.config.Proxies {
		if strings.HasPrefix(strings.ToLower(strings.TrimSpace(proxy)), "https://") {
			log.Warn("The proxy is given with https://, but the agent has no TLS settings, so it connects in plaintext",
				"proxy", a.endpoints[i])
		}
	}
}

func checkSettings(config Config) error {
	var problems []error
	if !isHeaderValue(config.Token) {
		problems = append(problems, errors.New("the token has a character a header can't"))
	}
	if config.ScrapeTimeout < 0 {
		problems = append(problems, fmt.Errorf("ScrapeTimeout is negative: %v", config.ScrapeTimeout))
	}
	if config.MaxConcurrentScrapes < 0 {
		problems = append(problems, fmt.Errorf("MaxConcurrentScrapes is negative: %d", config.MaxConcurrentScrapes))
	}
	return errors.Join(problems...)
}

func (a *Agent) addEndpoints(proxies []string) error {
	if len(proxies) == 0 {
		return errors.New("no proxy to connect to")
	}
	var problems []error
	for _, proxy := range proxies {
		endpoint, err := parseEndpoint(proxy)
		if err != nil {
			problems = append(problems, err)
		}
		a.endpoints = append(a.endpoints, endpoint)
	}
	return errors.Join(problems...)
}

func (a *Agent) addPaths(paths []Path) error {
	if len(paths) == 0 {
		return errors.New("no path to serve")
	}
	var problems []error
	for _, path := range paths {
		name := strings.TrimPrefix(path.Path, "/")
		if problem := pathProblem(name); problem != "" {
			problems = append(problems, fmt.Errorf("the path %q %s", path.Path, problem))
		}
		if a.servedPath(name) != nil {
			problems = append(problems, fmt.Errorf("the path %q is given twice", name))
		}
		if path.Handler == nil {
			problems = append(problems, fmt.Errorf("the path %q has no handler", path.Path))
		}
		labels, err := labelsJSON(path.Labels)
		if err != nil {
			problems = append(problems, fmt.Errorf("the path %q: %w", path.Path, err))
		}
		a.paths = append(a.paths, &servedPath{
			name: name, handler: path.Handler, labels: labels, lostAt: map[string]string{},
		})
	}
	return errors.Join(problems...)
}

func transport(config Config) credentials.TransportCredentials {
	if config.TLS != nil {
		return credentials.NewTLS(config.TLS)
	}
	return insecure.NewCredentials()
}

func dialOptions(config Config) []grpc.DialOption {
	return []grpc.DialOption{
		// The proxy publishes no service config, so gRPC needn't look in DNS for one
		grpc.WithDisableServiceConfig(),
		// The program may have replaced gRPC's with one that takes only the program's messages
		grpc.WithDefaultCallOptions(grpc.ForceCodecV2(pb.Codec{})),
		grpc.WithUnaryInterceptor(func(
			ctx context.Context, method string, request, answer any, conn *grpc.ClientConn, invoke grpc.UnaryInvoker,
			options ...grpc.CallOption,
		) error {
			ctx, cancel := context.WithTimeout(toProxy(ctx, config.Token), unaryDeadline)
			defer cancel()
			return invoke(ctx, method, request, answer, conn, options...)
		}),
		grpc.WithStreamInterceptor(func(
			ctx context.Context, stream *grpc.StreamDesc, conn *grpc.ClientConn, method string, open grpc.Streamer,
			options ...grpc.CallOption,
		) (grpc.ClientStream, error) {
			return open(toProxy(ctx, config.Token), stream, conn, method, options...)
		}),
	}
}

// toProxy returns ctx for a call to the proxy, with the agent's token and none of the metadata the program put in the
// context it gave Run. Only the channel's interceptors use it: a handler gets its request's context from Run's, and
// with the token in that one, the handler's own gRPC calls would send it elsewhere.
func toProxy(ctx context.Context, token string) context.Context {
	md := metadata.MD{}
	if token != "" {
		md.Set(pb.AgentTokenHeader, token)
	}
	return metadata.NewOutgoingContext(ctx, md)
}

// Run connects the agent to a proxy and answers the proxy's scrapes until ctx is done, then disconnects and returns nil.
// It never gives up: when it can't connect, or a connection drops, it tries again every 3 seconds, and logs why.
//
// It returns an error only when the agent is already running. A handler that hasn't returned by the time Run does is
// left behind, its request's context done. So are a few of gRPC's goroutines, for some seconds, when the network is gone
// as Run ends.
func (a *Agent) Run(ctx context.Context) error {
	if !a.running.CompareAndSwap(false, true) {
		return errors.New("agent: the agent is already running")
	}
	defer a.running.Store(false)
	defer a.config.Logger.Info("The agent stopped")

	a.current.Store(0)
	a.warned = map[warning]map[string]time.Time{}
	// Paths lost in an earlier Run are taken again, as a newly started agent takes its own
	for _, path := range a.paths {
		clear(path.lostAt)
	}
	for {
		started := time.Now()
		registered, err := a.connect(ctx)
		if ctx.Err() != nil {
			return nil
		}
		a.warnOfFailure(err)
		// The list is an order of preference, so a connection that worked and dropped starts it again
		next := 0
		if !registered || errors.Is(err, errNothingToServe) {
			next = (int(a.current.Load()) + 1) % len(a.endpoints)
		}
		a.current.Store(int32(next))
		if !sleep(ctx, reconnectPause-time.Since(started)) {
			return nil
		}
	}
}

// String returns the agent's name and proxy, so that logging an agent shows none of its settings, the token among them.
func (a *Agent) String() string {
	return fmt.Sprintf("agent %q at %s", a.config.Name, a.ProxyEndpoint())
}

// GoString is String, for %#v.
func (a *Agent) GoString() string { return a.String() }

// Connected says whether the agent is registered with a proxy, for a health check. A program can do its work without
// its metrics, so think twice before failing its liveness check on it.
func (a *Agent) Connected() bool { return a.connected.Load() }

// ProxyEndpoint returns the proxy the agent is connected to or, when Connected is false, the one it's trying.
func (a *Agent) ProxyEndpoint() string { return a.endpoints[a.current.Load()] }

// connect makes one attempt at a proxy, on a connection of its own, and returns why it ended, and whether the agent had
// registered. The connection isn't kept for the next attempt: gRPC would dial again only after a backoff, which grows to
// 2 minutes.
func (a *Agent) connect(ctx context.Context) (registered bool, err error) {
	ctx, end := context.WithCancelCause(ctx)
	defer end(nil)
	binding := &binding{TransportCredentials: a.transport, retire: end}
	target, dialer := a.network.route(a.ProxyEndpoint())
	options := append([]grpc.DialOption{grpc.WithTransportCredentials(binding), dialer}, a.dialOptions...)
	conn, err := grpc.NewClient(target, options...)
	if err != nil {
		return false, err
	}
	defer closeSoon(conn)
	registered, err = newConnection(a, conn, binding).run(ctx)
	// A call that was cut short as the connection was retired says only that it was canceled
	return registered, cmp.Or(context.Cause(ctx), err)
}

// closeSoon closes conn, and leaves gRPC to finish by itself past closeTime. It can take 5 seconds more when no name
// server answers, or the connection takes no more bytes, and a program that stops, or the next attempt, waits for it.
func closeSoon(conn *grpc.ClientConn) {
	closed := make(chan struct{})
	go func() {
		defer close(closed)
		_ = conn.Close()
	}()
	select {
	case <-closed:
	case <-time.After(closeTime):
	}
}

// warning is what the agent warns of: a call that fails at a proxy, or a path the proxy refuses.
type warning struct{ endpoint, of string }

func (a *Agent) warnOfFailure(err error) {
	call := ""
	if step, ok := errors.AsType[*stepError](err); ok {
		call = step.step
	}
	text := cut(err.Error(), maxCause)
	if strings.HasSuffix(text, "produced zero addresses") { // All gRPC says of a name DNS doesn't know
		text += ": the proxy's host name wasn't found"
	}
	// gRPC gives most failures to connect the same code, and only text for why
	cause := digit.ReplaceAllString(text, "")
	a.warn(call, cause, "The agent isn't connected to its proxy, and tries again", "error", text)
}

// What differs in an error's text each time the same failure repeats, as in the port the agent dialed from, or the time
// at which a certificate had expired.
var digit = regexp.MustCompile(`\d`)

// warn logs that a call failed, or that the proxy refused a path. An agent that can't connect tries every 3 seconds and
// can fail the same way each time, so what isn't news it logs at DEBUG.
func (a *Agent) warn(of, cause, message string, args ...any) {
	failure := warning{endpoint: a.ProxyEndpoint(), of: of}
	level := slog.LevelDebug
	if a.isNews(failure, cause) {
		level = slog.LevelWarn
	}
	a.config.Logger.Log(context.Background(), level, message, append(args, "proxy", failure.endpoint)...)
}

// isNews says whether a failure is worth a warning, which one with a cause the agent warned of less than 10 minutes ago
// isn't.
func (a *Agent) isNews(failure warning, cause string) bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	warned := a.warned[failure]
	if warned == nil {
		warned = map[string]time.Time{}
		a.warned[failure] = warned
	}
	maps.DeleteFunc(warned, func(_ string, at time.Time) bool { return time.Since(at) >= warningInterval })
	if _, again := warned[cause]; again || len(warned) == maxWarnedCauses {
		return false
	}
	warned[cause] = time.Now()
	return true
}

// sleep waits for d, and returns false at once if ctx is done first.
func sleep(ctx context.Context, d time.Duration) bool {
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-timer.C:
		return true
	case <-ctx.Done():
		return false
	}
}
