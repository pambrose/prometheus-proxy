package agent

import (
	"context"
	"errors"
	"fmt"
	"io"
	"iter"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unicode"
	"unicode/utf8"

	"google.golang.org/grpc"
	"google.golang.org/grpc/metadata"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/emptypb"

	"github.com/pambrose/prometheus-proxy/go/internal/pb"
)

// The timings of a connection, which are the JVM agent's defaults (docs/AGENT_PROTOCOL.md).
const (
	unaryDeadline = 30 * time.Second
	// How long the agent sends nothing before a heartbeat, and the most one may take.
	heartbeatInterval = 5 * time.Second
	// How many heartbeats in a row fail before the connection is taken for gone.
	maxHeartbeatFailures = 3
	// How long a refused path waits for its first retry, and its second; each wait after that is twice the last.
	pathRetryWait    = 10 * time.Second
	maxPathRetryWait = 5 * time.Minute
)

// How many scrapes wait for one to end. The proxy queues no more than 50 for an agent by default.
const maxWaitingScrapes = 64

// The most characters of an agent's ID the agent takes.
const maxAgentIDLength = 64

var (
	errStreamEnded    = errors.New("the proxy ended the stream")
	errNothingToServe = errors.New("the proxy refused every path")
)

// stepError is what ended a connection, or an attempt at one, and which of its calls it came from.
type stepError struct {
	step string
	err  error
}

func (e *stepError) Error() string { return e.step + ": " + e.err.Error() }
func (e *stepError) Unwrap() error { return e.err }

// connection is an agent's connection to a proxy, from its first call to the end of any of its streams.
type connection struct {
	agent    *Agent
	client   pb.Client
	endpoint string
	started  time.Time

	agentID   string        // The ID the proxy gave the agent, for this connection
	keepalive time.Duration // How long a response stream may be quiet, or 0 for as long as it likes
	served    int           // How many paths the proxy has taken

	tasks     sync.WaitGroup
	scrapes   chan scrape  // Those to run
	responses chan answer  // Those to send whole
	chunked   chan answer  // Those to send in chunks
	lastSent  atomic.Int64 // When the agent last sent word the proxy counts, as a time.Duration since started
	refused   []*refusedPath
}

type scrape struct {
	request *pb.ScrapeRequest
	arrived time.Time
}

type answer struct {
	scrapeID int64
	result   *result
}

// refusedPath is a path the proxy refused for a cause that can clear, and when to try it again.
type refusedPath struct {
	path     *servedPath
	due      time.Time
	nextWait time.Duration
}

func newRefusedPath(path *servedPath) *refusedPath {
	return &refusedPath{path: path, due: time.Now().Add(pathRetryWait), nextWait: pathRetryWait}
}

func (r *refusedPath) backOff() {
	r.due = time.Now().Add(r.nextWait)
	r.nextWait = min(r.nextWait*2, maxPathRetryWait)
}

func newConnection(a *Agent, conn grpc.ClientConnInterface, endpoint string) *connection {
	return &connection{
		agent:     a,
		client:    pb.NewClient(conn),
		endpoint:  endpoint,
		started:   time.Now(),
		scrapes:   make(chan scrape, maxWaitingScrapes),
		responses: make(chan answer),
		chunked:   make(chan answer),
	}
}

// run registers the agent, then answers the proxy's scrapes until a stream ends, or ctx is done. It returns whether the
// agent had registered, and why the connection ended.
func (c *connection) run(ctx context.Context) (registered bool, err error) {
	if err := c.register(c.toProxy(ctx)); err != nil {
		return false, err
	}
	c.agent.connected.Store(true)
	defer c.agent.connected.Store(false)
	c.agent.log.Info("The agent is connected", "proxy", c.endpoint, "agent_id", c.agentID, "paths", c.served)

	// The first task to end ends the rest, and says why
	ctx, end := context.WithCancelCause(ctx)
	defer end(nil)
	for step, task := range map[string]func(context.Context) error{
		"readRequestsFromProxy":        c.readRequests,
		"writeResponsesToProxy":        c.writeResponses,
		"writeChunkedResponsesToProxy": c.writeChunkedResponses,
		"sendHeartBeat":                c.sendHeartbeats,
		"registerPath":                 c.retryPaths,
	} {
		c.tasks.Go(func() { end(&stepError{step, task(c.toProxy(ctx))}) })
	}
	for range c.agent.maxConcurrentScrapes {
		c.tasks.Go(func() { c.runScrapes(ctx) })
	}
	c.tasks.Wait()
	return true, context.Cause(ctx)
}

// toProxy returns ctx for calls to the proxy, with the agent's token and none of the metadata the program put in the
// context it gave Run. A handler is never given it, since its own calls would then send the token elsewhere.
func (c *connection) toProxy(ctx context.Context) context.Context {
	md := metadata.MD{}
	if c.agent.token != "" {
		md.Set("agent-token", c.agent.token)
	}
	return metadata.NewOutgoingContext(ctx, md)
}

func (c *connection) register(ctx context.Context) error {
	if err := c.connectAgent(ctx); err != nil {
		return err
	}
	if err := c.registerAgent(ctx); err != nil {
		return &stepError{"registerAgent", err}
	}
	for _, path := range c.agent.paths {
		if err := c.registerNewPath(ctx, path); err != nil {
			return &stepError{"registerPath", err}
		}
	}
	if c.served == 0 && len(c.refused) == 0 {
		return &stepError{"registerPath", errNothingToServe}
	}
	return nil
}

// connectAgent gets the agent's ID from the proxy.
func (c *connection) connectAgent(ctx context.Context) error {
	connect, step := c.client.ConnectAgent, "connectAgent"
	if c.agent.transportFilterDisabled {
		connect, step = c.client.ConnectAgentWithTransportFilterDisabled, "connectAgentWithTransportFilterDisabled"
	}
	id, err := withDeadline(ctx, unaryDeadline, connect)
	if err != nil {
		return &stepError{step, err}
	}
	if problem := agentIDProblem(id); problem != "" {
		return &stepError{step, errors.New("the ID the proxy gave the agent " + problem)}
	}
	c.agentID = id
	return nil
}

func (c *connection) registerAgent(ctx context.Context) error {
	answer, err := withDeadline(ctx, unaryDeadline, func(ctx context.Context) (*pb.RegisterAgentResponse, error) {
		return c.client.RegisterAgent(ctx, &pb.RegisterAgentRequest{
			AgentId:              c.agentID,
			LaunchId:             c.agent.launchID,
			AgentName:            c.agent.name,
			HostName:             c.agent.hostName,
			Consolidated:         c.agent.consolidated,
			ProxyEndpoints:       c.agent.endpoints,
			CurrentEndpointIndex: c.agent.current.Load(),
			StreamKeepalives:     true,
		})
	})
	if err != nil {
		return err
	}
	if !answer.GetValid() {
		return errors.New("the proxy refused the agent: " + answer.GetReason())
	}
	// No more than a day, as a Duration can't hold every number of milliseconds
	millis := min(max(answer.GetStreamKeepaliveMillis(), 0), (24 * time.Hour).Milliseconds())
	c.keepalive = time.Duration(millis) * time.Millisecond
	return nil
}

func (c *connection) registerNewPath(ctx context.Context, path *servedPath) error {
	answer, err := c.registerPath(ctx, path)
	if err != nil {
		return err
	}
	if answer.GetValid() {
		return nil
	}
	cause := answer.GetRejectionCause()
	c.agent.log.Warn("The proxy refused a path",
		"path", path.name, "cause", cause, "reason", shown(answer.GetReason()), "retried", isRetryable(cause))
	if isRetryable(cause) {
		c.refused = append(c.refused, newRefusedPath(path))
	}
	return nil
}

func (c *connection) registerPath(ctx context.Context, path *servedPath) (*pb.RegisterPathResponse, error) {
	answer, err := withDeadline(ctx, unaryDeadline, func(ctx context.Context) (*pb.RegisterPathResponse, error) {
		return c.client.RegisterPath(ctx, &pb.RegisterPathRequest{
			AgentId:    c.agentID,
			Path:       path.name,
			Labels:     path.labels,
			TargetUrl:  inProcess,
			PathSource: "STATIC",
		})
	})
	if err == nil {
		c.noteSent()
		if answer.GetValid() {
			c.served++
		}
	}
	return answer, err
}

// isRetryable says whether what a path was refused for can clear while the agent stays connected.
func isRetryable(cause pb.PathRejectionCause) bool {
	switch cause {
	case pb.PathRejectionCause_HELD_BY_ANOTHER_IDENTITY,
		pb.PathRejectionCause_CONSOLIDATION_MISMATCH,
		pb.PathRejectionCause_HELD_BY_ANOTHER_AGENT,
		pb.PathRejectionCause_PATH_FULL,
		pb.PathRejectionCause_PATH_BUDGET_FULL:
		return true
	default:
		return false
	}
}

// retryPaths registers each refused path again as it falls due, until ctx is done, or the agent has none left to serve
// or to wait for.
func (c *connection) retryPaths(ctx context.Context) error {
	for len(c.refused) > 0 {
		next := slices.MinFunc(c.refused, func(a, b *refusedPath) int { return a.due.Compare(b.due) })
		if !sleep(ctx, time.Until(next.due)) {
			return ctx.Err()
		}
		if c.retry(ctx, next) {
			c.refused = slices.DeleteFunc(c.refused, func(r *refusedPath) bool { return r == next })
		}
	}
	if c.served == 0 {
		return errNothingToServe
	}
	<-ctx.Done()
	return ctx.Err()
}

// retry registers a refused path again, and returns whether that settled it, one way or the other.
func (c *connection) retry(ctx context.Context, refused *refusedPath) (settled bool) {
	answer, err := c.registerPath(ctx, refused.path)
	cause := answer.GetRejectionCause()
	log := c.agent.log.With("path", refused.path.name)
	switch {
	case answer.GetValid():
		log.Info("The proxy took a path it had refused")
		return true
	case err != nil || isRetryable(cause):
		// A call that failed says nothing of the path, and if the connection is gone, its streams say so
		log.Debug("A refused path isn't registered yet", "cause", cause, "error", err)
		refused.backOff()
		return false
	default:
		log.Warn("The proxy refused a path, which isn't tried again on this connection",
			"cause", cause, "reason", shown(answer.GetReason()))
		return true
	}
}

func (c *connection) readRequests(ctx context.Context) error {
	stream, err := c.client.ReadRequests(ctx, &pb.AgentInfo{AgentId: c.agentID})
	if err != nil {
		return err
	}
	for {
		request, err := stream.Recv()
		if err != nil {
			return streamError(err)
		}
		if request.GetKeepalive() {
			continue
		}
		select {
		case c.scrapes <- scrape{request: request, arrived: time.Now()}:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
}

// runScrapes runs one scrape after another until ctx is done. It never waits for a handler any longer than that.
func (c *connection) runScrapes(ctx context.Context) {
	for {
		select {
		case s := <-c.scrapes:
			r := c.agent.scrape(ctx, s.request, s.arrived)
			answers := c.responses
			if r.isChunked() {
				answers = c.chunked
			}
			select {
			case answers <- answer{scrapeID: s.request.GetScrapeId(), result: r}:
			case <-ctx.Done():
				return
			}
		case <-ctx.Done():
			return
		}
	}
}

func (c *connection) writeResponses(ctx context.Context) error {
	return c.write(ctx, c.client.WriteResponses, c.responses, &pb.ScrapeResponse{Keepalive: true},
		func(a answer) iter.Seq[proto.Message] {
			return func(yield func(proto.Message) bool) { yield(a.result.response(c.agentID, a.scrapeID)) }
		})
}

// Sends one result's chunks after another's, never mixed.
func (c *connection) writeChunkedResponses(ctx context.Context) error {
	return c.write(ctx, c.client.WriteChunkedResponses, c.chunked, &pb.ChunkedScrapeResponse{Keepalive: true},
		func(a answer) iter.Seq[proto.Message] {
			return func(yield func(proto.Message) bool) {
				for chunk := range a.result.chunks(c.agentID, a.scrapeID) {
					if !yield(chunk) {
						return
					}
				}
			}
		})
}

// write sends each of answers, as messages gives it, on the stream that open opens, and keepalive whenever the stream
// has been quiet for as long as the proxy said.
func (c *connection) write(
	ctx context.Context, open func(context.Context) (grpc.ClientStream, error), answers <-chan answer,
	keepalive proto.Message, messages func(answer) iter.Seq[proto.Message],
) error {
	stream, err := open(ctx)
	if err != nil {
		return err
	}
	// The proxy answers only as it ends the stream. Unless something waits for that, it shows only when the next result
	// is sent, and the proxy sends no scrapes to an agent it has let go of.
	ended := make(chan error, 1)
	c.tasks.Go(func() { ended <- stream.RecvMsg(&emptypb.Empty{}) })

	for {
		select {
		case err := <-ended:
			return streamError(err)
		case <-c.quiet():
			err = stream.SendMsg(keepalive)
		case a := <-answers:
			err = c.send(stream, messages(a))
		}
		if errors.Is(err, io.EOF) {
			// All SendMsg says of a stream that has ended; the proxy's answer says why
			return streamError(<-ended)
		}
		if err != nil {
			return err
		}
	}
}

// quiet returns a channel that tells when a stream has been quiet for long enough to send a keepalive, and never does
// for a proxy that asks for none, which would take one for a result.
func (c *connection) quiet() <-chan time.Time {
	if c.keepalive == 0 {
		return nil
	}
	return time.After(c.keepalive)
}

func (c *connection) send(stream grpc.ClientStream, messages iter.Seq[proto.Message]) error {
	for message := range messages {
		if err := stream.SendMsg(message); err != nil {
			return err
		}
		c.noteSent()
	}
	return nil
}

func streamError(err error) error {
	if err == nil || errors.Is(err, io.EOF) {
		return errStreamEnded
	}
	return err
}

// sendHeartbeats tells the proxy the agent is there whenever nothing else has for a while, until the proxy doesn't know
// the agent, or doesn't answer.
func (c *connection) sendHeartbeats(ctx context.Context) error {
	failures := 0
	for {
		if wait := heartbeatInterval - (time.Since(c.started) - time.Duration(c.lastSent.Load())); wait > 0 {
			if !sleep(ctx, wait) {
				return ctx.Err()
			}
			continue
		}
		c.noteSent()
		answer, err := withDeadline(ctx, heartbeatInterval, func(ctx context.Context) (*pb.HeartBeatResponse, error) {
			return c.client.SendHeartBeat(ctx, &pb.HeartBeatRequest{AgentId: c.agentID})
		})
		switch {
		case ctx.Err() != nil:
			return ctx.Err()
		case err != nil:
			failures++
			if failures == maxHeartbeatFailures {
				return fmt.Errorf("%d heartbeats in a row failed: %w", failures, err)
			}
		case !answer.GetValid():
			return errors.New("the proxy no longer knows the agent: " + answer.GetReason())
		default:
			failures = 0
		}
	}
}

// noteSent puts off the next heartbeat, for a message the proxy counts as word from the agent. A stream's keepalive
// isn't one.
func (c *connection) noteSent() { c.lastSent.Store(int64(time.Since(c.started))) }

func withDeadline[A any](ctx context.Context, d time.Duration, call func(context.Context) (A, error)) (A, error) {
	ctx, cancel := context.WithTimeout(ctx, d)
	defer cancel()
	return call(ctx)
}

// agentIDProblem returns why the agent can't take id as its ID, or "" when it can. The ID goes in the agent's log, and
// in every message.
func agentIDProblem(id string) string {
	switch {
	case strings.TrimSpace(id) == "":
		return "is missing or blank"
	case !utf8.ValidString(id):
		return "isn't UTF-8"
	case utf8.RuneCountInString(id) > maxAgentIDLength:
		return fmt.Sprintf("is longer than %d characters", maxAgentIDLength)
	case strings.ContainsFunc(id, func(r rune) bool { return unicode.In(r, unicode.Cc, unicode.Cf, unicode.Zl, unicode.Zp) }):
		return "holds a control or formatting character"
	default:
		return ""
	}
}
