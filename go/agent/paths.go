package agent

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"sync"
	"time"

	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"

	"github.com/pambrose/prometheus-proxy/go/internal/pb"
)

// How long a path the agent doesn't have waits for its first retry, and its second; each wait after that is twice the
// last. The JVM agent's defaults (docs/AGENT_PROTOCOL.md).
const (
	pathRetryWait    = 10 * time.Second
	maxPathRetryWait = 5 * time.Minute
)

// How many paths the agent asks for at once. It can have thousands, or lose them together, and the proxy allows a
// connection 64 open calls, its streams and heartbeats among them.
const maxAskedAtOnce = 16

var errNothingToServe = errors.New("the proxy refused every path")

// registration is a path the agent serves on a connection, or waits for. The connection's mu guards it.
type registration struct {
	path *servedPath
	// Nil while the agent has the path. While it waits, what tells it that no agent serves the path now, so that it asks
	// at once
	free    chan struct{}
	noticed bool // Whether the proxy has sent a notice of it since the agent last asked for it
}

// registerPaths asks for every path as the agent connects, several at once: over a slow link, an agent with thousands
// would take minutes to ask for one after another. The first call to fail ends the rest.
func (c *connection) registerPaths(ctx context.Context) error {
	ctx, end := context.WithCancelCause(ctx)
	defer end(nil)
	var asked sync.WaitGroup
	for _, path := range c.agent.paths {
		c.asking <- struct{}{} // Each call frees its place, once ctx is done at the latest
		asked.Go(func() {
			defer func() { <-c.asking }()
			if err := c.registerNewPath(ctx, path); err != nil {
				end(err)
			}
		})
	}
	asked.Wait()
	return context.Cause(ctx)
}

func (c *connection) registerNewPath(ctx context.Context, path *servedPath) error {
	answer, err := c.registerPath(ctx, path)
	if err != nil {
		return err
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if answer.GetValid() {
		delete(path.lostAt, c.agent.ProxyEndpoint())
		c.paths[path.name] = &registration{path: path}
		return nil
	}
	cause := answer.GetRejectionCause()
	retried := isRetryable(cause)
	if retried {
		c.paths[path.name] = &registration{path: path, free: make(chan struct{}, 1)}
	}
	c.agent.warn(path.name, cause.String(), "The proxy refused a path",
		"path", path.name, "cause", cause.String(), "reason", shown(answer.GetReason()), "retried", retried)
	return nil
}

// registerPath asks the proxy for a path, which it takes from an agent that serves it. But one that another agent took,
// here or at another proxy, is asked for only if no other agent serves it now, or the two would take it from each
// other.
func (c *connection) registerPath(ctx context.Context, path *servedPath) (*pb.RegisterPathResponse, error) {
	c.mu.Lock()
	lost := len(path.lostAt) > 0
	c.mu.Unlock()
	answer, err := c.client.RegisterPath(ctx, &pb.RegisterPathRequest{
		AgentId:    c.agentID,
		Path:       path.name,
		Labels:     path.labels,
		TargetUrl:  inProcess,
		PathSource: "STATIC",
		Reclaim:    lost,
	})
	if err != nil {
		return nil, err
	}
	if answer.GetRejectionCause() == pb.PathRejectionCause_INVALID_AGENT {
		// The proxy has dropped the agent, and answers its every registration so, which says nothing of the path. The
		// connection ends with its streams, or at the next heartbeat, which this answer mustn't put off.
		return nil, errUnknownAgent(answer.GetReason())
	}
	c.noteSent()
	if answer.GetRejectionCause() == pb.PathRejectionCause_HELD_BY_ANOTHER_AGENT {
		// The notice that says who has the path can come too late for this connection to read
		c.mu.Lock()
		defer c.mu.Unlock()
		if _, noted := path.lostAt[c.agent.ProxyEndpoint()]; !noted {
			path.lostAt[c.agent.ProxyEndpoint()] = ""
		}
	}
	return answer, nil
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

func (c *connection) countServed() int {
	served := 0
	for _, r := range c.paths {
		if r.free == nil {
			served++
		}
	}
	return served
}

// retryRefusedPaths starts to retry each path refused as the agent registered, for a cause that can clear.
func (c *connection) retryRefusedPaths(ctx context.Context) {
	c.mu.Lock()
	defer c.mu.Unlock()
	for _, r := range c.paths {
		if r.free != nil {
			c.tasks.Go(func() { c.retryPath(ctx, r) })
		}
	}
}

// retryPath tries to register a path until the proxy takes it, or refuses it for good, or ctx is done.
func (c *connection) retryPath(ctx context.Context, r *registration) {
	wait, next := pathRetryWait, pathRetryWait
	for {
		select {
		case <-time.After(wait):
		case <-r.free: // Read without mu, as only this goroutine changes it while the agent waits
			// The proxy says so only once, so if this try fails, the next mustn't wait as long as one for a path still held
			wait, next = pathRetryWait, pathRetryWait
		case <-ctx.Done():
			return
		}
		if c.retryInTurn(ctx, r) {
			return
		}
		wait, next = next, min(next*2, maxPathRetryWait)
	}
}

// retryInTurn retries a path once fewer than maxAskedAtOnce others are being asked for, or gives up when ctx is done.
func (c *connection) retryInTurn(ctx context.Context, r *registration) (settled bool) {
	select {
	case c.asking <- struct{}{}:
		defer func() { <-c.asking }()
		return c.retry(ctx, r)
	case <-ctx.Done():
		return true
	}
}

// retry registers a path again, and returns whether that settled it, one way or the other.
func (c *connection) retry(ctx context.Context, r *registration) (settled bool) {
	c.mu.Lock()
	r.noticed = false
	c.mu.Unlock()
	answer, err := c.registerPath(ctx, r.path)
	cause := answer.GetRejectionCause()

	c.mu.Lock()
	defer c.mu.Unlock()
	switch {
	case answer.GetValid() && !r.noticed:
		delete(r.path.lostAt, c.agent.ProxyEndpoint())
		r.free = nil
		c.agent.config.Logger.Info("The proxy took a path the agent was waiting for", "path", r.path.name)
		return true
	// Not settled. A failed call says nothing of the path, and if the connection is gone, its streams say so. Nor does an
	// accepted one settle it when a notice came meanwhile: notices come on another stream, so this one can be of a later
	// takeover. Asking again tells.
	case err != nil || answer.GetValid() || isRetryable(cause):
		c.agent.config.Logger.Debug("The agent still waits for a path",
			"path", r.path.name, "cause", cause.String(), "error", shown(fmt.Sprint(err)))
		return false
	default:
		// If it was lost it still is, so the next connection only reclaims it: another agent may serve it by then
		delete(c.paths, r.path.name)
		c.agent.warn(r.path.name, cause.String(), "The proxy refused a path, which isn't tried again on this connection",
			"path", r.path.name, "cause", cause.String(), "reason", shown(answer.GetReason()))
		if len(c.paths) == 0 {
			c.end(&stepError{"registerPath", errNothingToServe})
		}
		return true
	}
}

// readPathNotices reads what the proxy says of the agent's paths that other agents take.
func (c *connection) readPathNotices(ctx context.Context) error {
	err := read(ctx, c, c.client.ReadPathNotices, func(notice *pb.PathNotice) error {
		c.notePathNotice(ctx, notice)
		return nil
	})
	if status.Code(err) == codes.Unimplemented {
		// The proxy is older than the notices, and works without them
		<-ctx.Done()
		return ctx.Err()
	}
	return err
}

// notePathNotice takes the proxy's word that another agent took a path from this one, or that none serves it any more.
// Either way the path is lost here, until the proxy takes the agent's reclaim of it: the proxy keeps only its last
// notice of a path, so the second can come without the first. The second also comes for a path the proxy refused the
// agent, which may never have had it. A reclaim does for that one too: it takes the path only if no other agent got it
// first.
func (c *connection) notePathNotice(ctx context.Context, notice *pb.PathNotice) {
	c.mu.Lock()
	defer c.mu.Unlock()
	r := c.paths[notice.GetPath()]
	if r == nil {
		return // A keepalive, which has no path, or of a path the proxy has refused for good
	}
	r.noticed = true
	if r.free == nil {
		r.free = make(chan struct{}, 1)
		c.tasks.Go(func() { c.retryPath(ctx, r) })
	}
	proxy := c.agent.ProxyEndpoint()
	holder := cmp.Or(notice.GetHeldByAgentName(), notice.GetHeldByAgentId())
	if holder == "" {
		c.agent.config.Logger.Info("No agent serves a path the agent was waiting for; asking for it", "path", r.path.name)
		select {
		case r.free <- struct{}{}:
		default:
		}
	} else if holder != r.path.lostAt[proxy] { // The proxy says who has a path each time it refuses the agent's reclaim
		// Each takeover is news, not a failure that repeats, so it isn't Agent.warn's
		c.agent.config.Logger.Warn("Another agent took a path, which this one takes back once it's free",
			"path", r.path.name, "by", shown(holder), "proxy", proxy)
	}
	r.path.lostAt[proxy] = holder
}
