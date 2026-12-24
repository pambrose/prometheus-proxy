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
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"strings"
	"sync/atomic"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/status"
)

const (
	// The least time from one attempt to connect to the next.
	reconnectPause = 3 * time.Second
	// How long a failure that repeats is logged only at DEBUG after a warning of it.
	warningInterval = 10 * time.Minute
)

// Agent connects to a proxy, and answers the scrapes the proxy sends it with its paths' handlers.
type Agent struct {
	name                    string
	hostName                string
	launchID                string
	endpoints               []string
	paths                   []*servedPath
	token                   string
	consolidated            bool
	transportFilterDisabled bool
	scrapeTimeout           time.Duration
	maxConcurrentScrapes    int
	dialOptions             []grpc.DialOption
	log                     *slog.Logger

	running   atomic.Bool
	connected atomic.Bool
	current   atomic.Int32 // The index of the endpoint it's connected to, or tries next
}

// New returns an agent with the settings in config, or an error that names every one that can't work. It connects to
// nothing: Run does.
func New(config Config) (*Agent, error) {
	hostName, err := os.Hostname()
	if err != nil {
		hostName = "unknown"
	}
	a := &Agent{
		name:                    config.Name,
		hostName:                hostName,
		launchID:                rand.Text(),
		token:                   config.Token,
		consolidated:            config.Consolidated,
		transportFilterDisabled: config.TransportFilterDisabled,
		scrapeTimeout:           config.ScrapeTimeout,
		maxConcurrentScrapes:    config.MaxConcurrentScrapes,
		dialOptions:             dialOptions(config),
		log:                     config.Logger,
	}
	if a.name == "" {
		a.name = "Unnamed-" + hostName
	}
	// Neither has to be UTF-8, which a message's strings do
	a.name, a.hostName = strings.ToValidUTF8(a.name, "?"), strings.ToValidUTF8(a.hostName, "?")
	if a.scrapeTimeout == 0 {
		a.scrapeTimeout = defaultScrapeTimeout
	}
	if a.maxConcurrentScrapes == 0 {
		a.maxConcurrentScrapes = defaultMaxConcurrentScrapes
	}
	if a.log == nil {
		a.log = slog.Default()
	}
	if err := errors.Join(a.checkSettings(config), a.addEndpoints(config.Proxies), a.addPaths(config.Paths)); err != nil {
		return nil, fmt.Errorf("agent: %w", err)
	}
	return a, nil
}

func (a *Agent) checkSettings(config Config) error {
	var problems []error
	if !isHeaderValue(config.Token) {
		problems = append(problems, errors.New("the token has a character a header can't"))
	}
	if !isHeaderValue(config.Authority) || strings.ContainsAny(config.Authority, " /") {
		problems = append(problems, fmt.Errorf("the Authority %q isn't a host name", config.Authority))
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
		if err == nil {
			// Connects to nothing, but refuses settings that contradict each other, such as an authority that isn't the
			// TLS server name
			var conn *grpc.ClientConn
			if conn, err = a.dial(endpoint); err == nil {
				err = conn.Close()
			}
		}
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
	taken := map[string]bool{}
	for _, path := range paths {
		name := strings.TrimPrefix(path.Path, "/")
		if problem := pathProblem(name); problem != "" {
			problems = append(problems, fmt.Errorf("the path %q %s", path.Path, problem))
		}
		if taken[name] {
			problems = append(problems, fmt.Errorf("the path %q is given twice", name))
		}
		taken[name] = true
		if path.Handler == nil {
			problems = append(problems, fmt.Errorf("the path %q has no handler", path.Path))
		}
		labels, err := labelsJSON(path.Labels)
		if err != nil {
			problems = append(problems, fmt.Errorf("the path %q: %w", path.Path, err))
		}
		a.paths = append(a.paths, &servedPath{name: name, handler: path.Handler, labels: labels})
	}
	return errors.Join(problems...)
}

func dialOptions(config Config) []grpc.DialOption {
	transport := insecure.NewCredentials()
	if config.TLS != nil {
		transport = credentials.NewTLS(config.TLS)
	}
	// The proxy publishes no service config, so gRPC needn't look in DNS for one
	options := []grpc.DialOption{grpc.WithTransportCredentials(transport), grpc.WithDisableServiceConfig()}
	if config.Authority != "" {
		options = append(options, grpc.WithAuthority(config.Authority))
	}
	return options
}

func (a *Agent) dial(endpoint string) (*grpc.ClientConn, error) {
	return grpc.NewClient("dns:///"+endpoint, a.dialOptions...)
}

// Run connects the agent to a proxy and answers the proxy's scrapes until ctx is done, then disconnects and returns nil.
// It never gives up: when it can't connect, or a connection drops, it tries again every 3 seconds, and logs why.
//
// It returns an error only when the agent is already running. A handler that hasn't returned by the time Run does is
// left behind, its request's context done.
func (a *Agent) Run(ctx context.Context) error {
	if !a.running.CompareAndSwap(false, true) {
		return errors.New("agent: the agent is already running")
	}
	defer a.running.Store(false)
	defer a.log.Info("The agent stopped")

	a.current.Store(0)
	warnings := map[warning]time.Time{}
	for {
		started, endpoint := time.Now(), a.ProxyEndpoint()
		registered, err := a.connect(ctx, endpoint)
		if ctx.Err() != nil {
			return nil
		}
		a.logFailure(warnings, endpoint, err)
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

// Connected says whether the agent is registered with a proxy, for a health check. A program can do its work without
// its metrics, so think twice before failing its liveness check on it.
func (a *Agent) Connected() bool { return a.connected.Load() }

// ProxyEndpoint returns the proxy the agent is connected to or, when Connected is false, the one it's trying.
func (a *Agent) ProxyEndpoint() string { return a.endpoints[a.current.Load()] }

// connect makes one attempt at a proxy, on a connection of its own, and returns why it ended, and whether the agent had
// registered. The connection isn't kept for the next attempt: gRPC would dial again only after a backoff, which grows to
// 2 minutes.
func (a *Agent) connect(ctx context.Context, endpoint string) (registered bool, err error) {
	conn, err := a.dial(endpoint)
	if err != nil {
		return false, err
	}
	defer func() { _ = conn.Close() }()
	return newConnection(a, conn, endpoint).run(ctx)
}

// warning is what tells one failure from another: its message can differ each time, as by the port it was dialed from.
type warning struct {
	endpoint, step string
	code           codes.Code
}

func (a *Agent) logFailure(warnings map[warning]time.Time, endpoint string, err error) {
	failure := warning{endpoint: endpoint, code: status.Code(err)}
	if step := (*stepError)(nil); errors.As(err, &step) {
		failure.step, failure.code = step.step, status.Code(step.err)
	}
	level := slog.LevelDebug
	if last, warned := warnings[failure]; !warned || time.Since(last) >= warningInterval {
		level = slog.LevelWarn
		warnings[failure] = time.Now()
	}
	a.log.Log(context.Background(), level, "The agent isn't connected to its proxy, and tries again",
		"proxy", endpoint, "error", shown(err.Error()))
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
