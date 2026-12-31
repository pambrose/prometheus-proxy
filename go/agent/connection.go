package agent

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"io"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unicode"
	"unicode/utf8"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/emptypb"

	"github.com/pambrose/prometheus-proxy/go/internal/pb"
)

// The timings of a connection, which are the JVM agent's defaults (docs/AGENT_PROTOCOL.md).
const (
	// How long the agent sends nothing before a heartbeat, and the most one may take.
	heartbeatInterval = 5 * time.Second
	// How many heartbeats in a row fail before the connection is taken for gone.
	maxHeartbeatFailures = 3
	// How late the proxy's keepalive on a stream may be before the stream's connection is taken for gone.
	keepaliveGrace = time.Minute
	// How long a stream may be quiet when the proxy sends no keepalives: longer than any lasts, and one a Duration holds.
	forEver = 100 * 365 * 24 * time.Hour
)

// How many scrapes wait for one to end: as many as the proxy has in flight at once by default. One left on the stream
// passes for new when it's read, though its client may have given up.
const maxWaitingScrapes = 1000

// The most characters of an agent's ID the agent takes.
const maxAgentIDLength = 64

var errStreamEnded = errors.New("the proxy ended the stream")

// stepError is what ended a connection, or an attempt at one, and which of its calls it came from.
type stepError struct {
	step string
	err  error
}

func (e *stepError) Error() string { return e.step + ": " + e.err.Error() }
func (e *stepError) Unwrap() error { return e.err }

// connection is an agent's connection to a proxy, from its first call to the end of any of its streams.
type connection struct {
	agent   *Agent
	client  pb.Client
	binding *binding // Whether the client's channel may dial again

	agentID   string        // The ID the proxy gave the agent, for this connection
	keepalive time.Duration // How long either side leaves a stream quiet, or 0 for as long as it likes

	paths  map[string]*registration // By their names, those the agent serves or waits for
	mu     sync.Mutex               // Guards them
	asking chan struct{}            // Holds one for each path being asked for

	end       context.CancelCauseFunc // Ends the connection, and says why; the first call counts
	tasks     sync.WaitGroup
	scrapes   chan scrape          // Those to run
	responses chan []proto.Message // Results to send whole, each one message
	chunked   chan []proto.Message // Results to send in chunks
	heartbeat *time.Timer          // Fires once the agent has sent nothing the proxy counts as word from it for a while
	sent      atomic.Int64         // How many such messages it has sent
}

type scrape struct {
	request *pb.ScrapeRequest
	arrived time.Time
}

func newConnection(a *Agent, conn grpc.ClientConnInterface, binding *binding) *connection {
	return &connection{
		agent:     a,
		client:    pb.NewClient(conn),
		binding:   binding,
		paths:     map[string]*registration{},
		asking:    make(chan struct{}, maxAskedAtOnce),
		scrapes:   make(chan scrape, maxWaitingScrapes),
		responses: make(chan []proto.Message),
		chunked:   make(chan []proto.Message),
		heartbeat: time.NewTimer(heartbeatInterval),
	}
}

// run registers the agent, then answers the proxy's scrapes until a stream ends, or ctx is done. It returns whether the
// agent had registered, and why the connection ended.
func (c *connection) run(ctx context.Context) (registered bool, err error) {
	if err := c.register(ctx); err != nil {
		return false, err
	}
	c.agent.connected.Store(true)
	defer c.agent.connected.Store(false)
	c.agent.config.Logger.Info("The agent is connected",
		"proxy", c.agent.ProxyEndpoint(), "agent_id", c.agentID, "paths", c.countServed())

	ctx, c.end = context.WithCancelCause(ctx)
	defer c.end(nil)
	c.retryRefusedPaths(ctx)
	for step, task := range map[string]func(context.Context) error{
		"readRequestsFromProxy":        c.readRequests,
		"readPathNoticesFromProxy":     c.readPathNotices,
		"writeResponsesToProxy":        c.writeResponses,
		"writeChunkedResponsesToProxy": c.writeChunkedResponses,
		"sendHeartBeat":                c.sendHeartbeats,
	} {
		c.tasks.Go(func() { c.end(&stepError{step, task(ctx)}) })
	}
	c.tasks.Go(func() { c.runScrapes(ctx) })
	c.tasks.Wait()
	return true, context.Cause(ctx)
}

func (c *connection) register(ctx context.Context) error {
	if err := c.connectAgent(ctx); err != nil {
		return &stepError{"connectAgent", err}
	}
	if err := c.registerAgent(ctx); err != nil {
		return &stepError{"registerAgent", err}
	}
	if err := c.registerPaths(ctx); err != nil {
		return &stepError{"registerPath", err}
	}
	if len(c.paths) == 0 {
		return &stepError{"registerPath", errNothingToServe}
	}
	return nil
}

// connectAgent gets the agent's ID from the proxy. The call for it depends on whether the proxy's transport filter is
// on, and the proxy refuses the other, which is how the agent finds out.
func (c *connection) connectAgent(ctx context.Context) error {
	id, err := c.askForID(ctx)
	if status.Code(err) == codes.FailedPrecondition {
		endpoint := c.agent.ProxyEndpoint()
		c.agent.filterOff[endpoint] = !c.agent.filterOff[endpoint]
		id, err = c.askForID(ctx)
	}
	if err != nil {
		return err
	}
	if problem := agentIDProblem(id); problem != "" {
		return errors.New("the ID the proxy gave the agent " + problem)
	}
	c.agentID = id
	// With the filter off, the ID is good on any connection
	if !c.agent.filterOff[c.agent.ProxyEndpoint()] {
		c.binding.bind()
	}
	return nil
}

func (c *connection) askForID(ctx context.Context) (string, error) {
	if c.agent.filterOff[c.agent.ProxyEndpoint()] {
		return c.client.ConnectAgentWithTransportFilterDisabled(ctx)
	}
	return c.client.ConnectAgent(ctx)
}

func (c *connection) registerAgent(ctx context.Context) error {
	answer, err := c.client.RegisterAgent(ctx, &pb.RegisterAgentRequest{
		AgentId:              c.agentID,
		LaunchId:             c.agent.launchID,
		AgentName:            c.agent.config.Name,
		HostName:             c.agent.hostName,
		Consolidated:         c.agent.config.Consolidated,
		ProxyEndpoints:       c.agent.endpoints,
		CurrentEndpointIndex: c.agent.current.Load(),
		PathNotices:          true,
		StreamKeepalives:     true,
	})
	if err != nil {
		return err
	}
	if !answer.GetValid() {
		return errors.New("the proxy refused the agent: " + answer.GetReason())
	}
	// A Duration can't hold every number of milliseconds
	millis := min(max(answer.GetStreamKeepaliveMillis(), 0), forEver.Milliseconds())
	c.keepalive = time.Duration(millis) * time.Millisecond
	return nil
}

func (c *connection) readRequests(ctx context.Context) error {
	return read(ctx, c, c.client.ReadRequests, func(request *pb.ScrapeRequest) error {
		if request.GetKeepalive() {
			return nil
		}
		select {
		case c.scrapes <- scrape{request: request, arrived: time.Now()}:
			return nil
		case <-ctx.Done():
			return ctx.Err()
		}
	})
}

// read has take handle each message of the stream from the proxy that open opens, until the stream ends. The proxy
// leaves none quiet for longer than its keepalives are apart, so one that is has lost its connection with nothing to say
// so. The heartbeats needn't show it: with the proxy's transport filter off, they may go over a newer connection by then.
func read[M any](
	ctx context.Context, c *connection,
	open func(context.Context, *pb.AgentInfo) (grpc.ServerStreamingClient[M], error), take func(*M) error,
) error {
	ctx, end := context.WithCancelCause(ctx)
	defer end(nil)
	stream, err := open(ctx, &pb.AgentInfo{AgentId: c.agentID})
	if err != nil {
		return err
	}
	longest := cmp.Or(c.keepalive, forEver) + keepaliveGrace
	overdue := time.AfterFunc(longest, func() {
		end(fmt.Errorf("the proxy sent nothing in %v, not even a keepalive", longest))
	})
	defer overdue.Stop()
	for {
		message, err := stream.Recv()
		if err != nil {
			return cmp.Or(context.Cause(ctx), streamError(err))
		}
		overdue.Stop() // The time take needs isn't the proxy's
		if err := take(message); err != nil {
			return err
		}
		overdue.Reset(longest)
	}
}

// runScrapes runs the proxy's scrapes until ctx is done, no more than MaxConcurrentScrapes at once. It takes one only
// once there's room to run it.
func (c *connection) runScrapes(ctx context.Context) {
	running := make(chan struct{}, c.agent.config.MaxConcurrentScrapes) // Takes no memory for its size
	for {
		select {
		case running <- struct{}{}:
		case <-ctx.Done():
			return
		}
		select {
		case s := <-c.scrapes:
			c.tasks.Go(func() {
				defer func() { <-running }()
				c.runScrape(ctx, s)
			})
		case <-ctx.Done():
			return
		}
	}
}

// runScrape runs a scrape, and hands its result to the stream it goes on. It waits for a handler no longer than ctx
// lasts, but for the moment one whose scrape had just timed out has to return (handlerStopTime).
func (c *connection) runScrape(ctx context.Context, s scrape) {
	r := c.agent.scrape(ctx, s.request, s.arrived)
	results := c.responses
	if r.isChunked() {
		results = c.chunked
	}
	select {
	case results <- r.messages(c.agentID, s.request.GetScrapeId()):
	case <-ctx.Done():
	}
}

func (c *connection) writeResponses(ctx context.Context) error {
	return c.write(ctx, c.client.WriteResponses, c.responses, &pb.ScrapeResponse{Keepalive: true})
}

// Sends one result's chunks after another's, never mixed.
func (c *connection) writeChunkedResponses(ctx context.Context) error {
	return c.write(ctx, c.client.WriteChunkedResponses, c.chunked, &pb.ChunkedScrapeResponse{Keepalive: true})
}

// write sends the messages of each of results on the stream that open opens, and keepalive whenever the stream has been
// quiet for as long as the proxy said.
func (c *connection) write(
	ctx context.Context, open func(context.Context) (grpc.ClientStream, error), results <-chan []proto.Message,
	keepalive proto.Message,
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
		case messages := <-results:
			err = c.send(stream, messages)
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

func (c *connection) send(stream grpc.ClientStream, messages []proto.Message) error {
	for _, message := range messages {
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
		select {
		case <-c.heartbeat.C:
		case <-ctx.Done():
			return ctx.Err()
		}
		answer, err := c.sendHeartbeat(ctx)
		switch {
		case err != nil:
			failures++
			if failures == maxHeartbeatFailures {
				return fmt.Errorf("%d heartbeats in a row failed: %w", failures, err)
			}
		case !answer.GetValid():
			return errUnknownAgent(answer.GetReason())
		default:
			failures = 0
		}
	}
}

func errUnknownAgent(reason string) error {
	return errors.New("the proxy no longer knows the agent: " + reason)
}

// sendHeartbeat takes one that fails for answered if the agent sent something else meanwhile: a heartbeat waits behind a
// result, and a slow link that is still taking one isn't gone.
func (c *connection) sendHeartbeat(ctx context.Context) (*pb.HeartBeatResponse, error) {
	c.noteSent()
	sent := c.sent.Load()
	ctx, cancel := context.WithTimeout(ctx, heartbeatInterval)
	defer cancel()
	answer, err := c.client.SendHeartBeat(ctx, &pb.HeartBeatRequest{AgentId: c.agentID})
	if err != nil && c.sent.Load() != sent {
		return &pb.HeartBeatResponse{Valid: true}, nil
	}
	return answer, err
}

// noteSent puts off the next heartbeat, for a message the proxy counts as word from the agent. A stream's keepalive
// isn't one.
func (c *connection) noteSent() {
	c.sent.Add(1)
	c.heartbeat.Reset(heartbeatInterval)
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
