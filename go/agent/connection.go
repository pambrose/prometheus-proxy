package agent

import (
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
	agent  *Agent
	client pb.Client

	agentID   string        // The ID the proxy gave the agent, for this connection
	keepalive time.Duration // How long a response stream may be quiet, or 0 for as long as it likes
	served    atomic.Int32  // How many paths the proxy has taken
	refused   []*servedPath // Those it refused for a cause that can clear

	tasks     sync.WaitGroup
	scrapes   chan scrape          // Those to run
	responses chan []proto.Message // Results to send whole, each one message
	chunked   chan []proto.Message // Results to send in chunks
	heartbeat *time.Timer          // Fires once the agent has sent nothing the proxy counts as word from it for a while
}

type scrape struct {
	request *pb.ScrapeRequest
	arrived time.Time
}

func newConnection(a *Agent, conn grpc.ClientConnInterface) *connection {
	return &connection{
		agent:     a,
		client:    pb.NewClient(conn),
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
		"proxy", c.agent.ProxyEndpoint(), "agent_id", c.agentID, "paths", c.served.Load())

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
		c.tasks.Go(func() { end(&stepError{step, task(ctx)}) })
	}
	for range c.agent.config.MaxConcurrentScrapes {
		c.tasks.Go(func() { c.runScrapes(ctx) })
	}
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
	for _, path := range c.agent.paths {
		if err := c.registerNewPath(ctx, path); err != nil {
			return &stepError{"registerPath", err}
		}
	}
	if c.served.Load() == 0 && len(c.refused) == 0 {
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
		StreamKeepalives:     true,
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
	c.agent.warn(path.name, cause, "The proxy refused a path",
		"path", path.name, "cause", cause, "reason", shown(answer.GetReason()), "retried", isRetryable(cause))
	if isRetryable(cause) {
		c.refused = append(c.refused, path)
	}
	return nil
}

func (c *connection) registerPath(ctx context.Context, path *servedPath) (*pb.RegisterPathResponse, error) {
	answer, err := c.client.RegisterPath(ctx, &pb.RegisterPathRequest{
		AgentId:    c.agentID,
		Path:       path.name,
		Labels:     path.labels,
		TargetUrl:  inProcess,
		PathSource: "STATIC",
	})
	if err == nil {
		c.noteSent()
		if answer.GetValid() {
			c.served.Add(1)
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

// retryPaths retries each refused path until ctx is done, or the agent has none left to serve or to wait for.
func (c *connection) retryPaths(ctx context.Context) error {
	var retries sync.WaitGroup
	for _, path := range c.refused {
		retries.Go(func() {
			wait, next := pathRetryWait, pathRetryWait
			for sleep(ctx, wait) && !c.retry(ctx, path) {
				wait, next = next, min(next*2, maxPathRetryWait)
			}
		})
	}
	retries.Wait()
	if c.served.Load() == 0 {
		return errNothingToServe
	}
	<-ctx.Done()
	return ctx.Err()
}

// retry registers a refused path again, and returns whether that settled it, one way or the other.
func (c *connection) retry(ctx context.Context, path *servedPath) (settled bool) {
	answer, err := c.registerPath(ctx, path)
	cause := answer.GetRejectionCause()
	switch {
	case answer.GetValid():
		c.agent.config.Logger.Info("The proxy took a path it had refused", "path", path.name)
		return true
	case err != nil || isRetryable(cause):
		// A call that failed says nothing of the path, and if the connection is gone, its streams say so
		c.agent.config.Logger.Debug("A refused path isn't registered yet",
			"path", path.name, "cause", cause, "error", shown(fmt.Sprint(err)))
		return false
	default:
		c.agent.warn(path.name, cause, "The proxy refused a path, which isn't tried again on this connection",
			"path", path.name, "cause", cause, "reason", shown(answer.GetReason()))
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

// runScrapes runs one scrape after another until ctx is done. It waits for a handler no longer than that, but for the
// moment one whose scrape had just timed out has to return (handlerStopTime).
func (c *connection) runScrapes(ctx context.Context) {
	for {
		select {
		case s := <-c.scrapes:
			r := c.agent.scrape(ctx, s.request, s.arrived)
			results := c.responses
			if r.isChunked() {
				results = c.chunked
			}
			select {
			case results <- r.messages(c.agentID, s.request.GetScrapeId()):
			case <-ctx.Done():
				return
			}
		case <-ctx.Done():
			return
		}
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
			return errors.New("the proxy no longer knows the agent: " + answer.GetReason())
		default:
			failures = 0
		}
	}
}

func (c *connection) sendHeartbeat(ctx context.Context) (*pb.HeartBeatResponse, error) {
	c.noteSent()
	ctx, cancel := context.WithTimeout(ctx, heartbeatInterval)
	defer cancel()
	return c.client.SendHeartBeat(ctx, &pb.HeartBeatRequest{AgentId: c.agentID})
}

// noteSent puts off the next heartbeat, for a message the proxy counts as word from the agent. A stream's keepalive
// isn't one.
func (c *connection) noteSent() { c.heartbeat.Reset(heartbeatInterval) }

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
