package agent

import (
	"cmp"
	"context"
	"errors"
	"fmt"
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

var errNothingToServe = errors.New("the proxy refused every path")

// registration is where one of the agent's paths stands on a connection, whose mu guards it.
type registration struct {
	path    *servedPath
	refused bool // For a cause that can't clear, so it isn't tried again on this connection
	// While the path is tried again, what tells that no agent serves it now, so the next try needn't wait
	free    chan struct{}
	notices int // How many the proxy has sent about it
}

func (c *connection) registerNewPath(ctx context.Context, path *servedPath) error {
	r := &registration{path: path}
	c.paths[path.name] = r
	answer, err := c.registerPath(ctx, path, path.lost)
	if err != nil {
		return err
	}
	if answer.GetValid() {
		path.lost, path.holder = false, ""
		return nil
	}
	cause := answer.GetRejectionCause()
	r.refused = !isRetryable(cause)
	if !r.refused {
		r.free = make(chan struct{}, 1)
	}
	c.agent.warn(path.name, cause, "The proxy refused a path",
		"path", path.name, "cause", cause, "reason", shown(answer.GetReason()), "retried", !r.refused)
	return nil
}

// registerPath asks the proxy for a path: only if no other agent serves it with reclaim, and otherwise whoever does.
func (c *connection) registerPath(
	ctx context.Context, path *servedPath, reclaim bool,
) (*pb.RegisterPathResponse, error) {
	answer, err := c.client.RegisterPath(ctx, &pb.RegisterPathRequest{
		AgentId:    c.agentID,
		Path:       path.name,
		Labels:     path.labels,
		TargetUrl:  inProcess,
		PathSource: "STATIC",
		Reclaim:    reclaim,
	})
	if err == nil {
		c.noteSent()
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

func (c *connection) countServed() int {
	served := 0
	for _, r := range c.paths {
		if !r.refused && r.free == nil {
			served++
		}
	}
	return served
}

// servesNothing says whether the agent has no path left to serve, or to wait for.
func (c *connection) servesNothing() bool {
	for _, r := range c.paths {
		if !r.refused {
			return false
		}
	}
	return true
}

func (c *connection) awaitNothingToServe(ctx context.Context) error {
	select {
	case <-c.nothingToServe:
		return errNothingToServe
	case <-ctx.Done():
		return ctx.Err()
	}
}

// retryRefusedPaths starts to retry each path refused as the agent registered, for a cause that can clear.
func (c *connection) retryRefusedPaths(ctx context.Context) {
	for _, r := range c.paths {
		if r.free != nil {
			c.tasks.Go(func() { c.retryPath(ctx, r) })
		}
	}
}

// retryPath tries to register a path until the proxy takes it, or refuses it for good, or ctx is done.
func (c *connection) retryPath(ctx context.Context, r *registration) {
	free := r.free // Which only this changes, once the path is settled
	wait, next := pathRetryWait, pathRetryWait
	for {
		select {
		case <-time.After(wait):
		case <-free:
		case <-ctx.Done():
			return
		}
		if c.retry(ctx, r) {
			return
		}
		wait, next = next, min(next*2, maxPathRetryWait)
	}
}

// retry registers a path again, and returns whether that settled it, one way or the other.
func (c *connection) retry(ctx context.Context, r *registration) (settled bool) {
	c.mu.Lock()
	lost, notices := r.path.lost, r.notices
	c.mu.Unlock()
	answer, err := c.registerPath(ctx, r.path, lost)
	cause := answer.GetRejectionCause()

	c.mu.Lock()
	defer c.mu.Unlock()
	switch {
	case answer.GetValid() && r.notices == notices:
		r.path.lost, r.path.holder, r.free = false, "", nil
		c.agent.config.Logger.Info("The proxy took a path the agent was waiting for", "path", r.path.name)
		return true
	// A call that failed says nothing of the path, and if the connection is gone, its streams say so. Nor is one the
	// proxy took sure to be the agent's still, when a notice came meanwhile: they come on another stream, so it can be
	// of what happened next. Asking again tells.
	case err != nil || answer.GetValid() || isRetryable(cause):
		c.agent.config.Logger.Debug("The agent still waits for a path",
			"path", r.path.name, "cause", cause, "error", shown(fmt.Sprint(err)))
		return false
	default:
		r.refused, r.free = true, nil
		c.agent.warn(r.path.name, cause, "The proxy refused a path, which isn't tried again on this connection",
			"path", r.path.name, "cause", cause, "reason", shown(answer.GetReason()))
		if c.servesNothing() {
			close(c.nothingToServe)
		}
		return true
	}
}

// readPathNotices reads what the proxy says of the agent's paths that other agents take.
func (c *connection) readPathNotices(ctx context.Context) error {
	stream, err := c.client.ReadPathNotices(ctx, &pb.AgentInfo{AgentId: c.agentID})
	for err == nil {
		var notice *pb.PathNotice
		if notice, err = stream.Recv(); err == nil {
			c.notePathNotice(ctx, notice)
		}
	}
	if status.Code(err) == codes.Unimplemented {
		// The proxy is older than the notices, and works without them
		<-ctx.Done()
		return ctx.Err()
	}
	return streamError(err)
}

// notePathNotice takes the proxy's word that another agent took a path from this one, or that none serves it any more.
// Either way the path is lost, until the proxy takes the agent's reclaim of it: the proxy keeps only its last notice of
// a path, so the second can come without the first.
func (c *connection) notePathNotice(ctx context.Context, notice *pb.PathNotice) {
	r := c.paths[notice.GetPath()]
	if r == nil {
		return // One with no path is a keepalive
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if r.refused {
		return
	}
	r.notices++
	if r.free == nil {
		r.free = make(chan struct{}, 1)
		c.tasks.Go(func() { c.retryPath(ctx, r) })
	}
	holder := cmp.Or(notice.GetHeldByAgentName(), notice.GetHeldByAgentId())
	switch holder {
	case "":
		c.agent.config.Logger.Info("No agent serves a path another had taken; taking it back", "path", r.path.name)
		select {
		case r.free <- struct{}{}:
		default:
		}
	case r.path.holder: // The proxy says who has a path each time it refuses the agent's reclaim
	default:
		c.agent.warn(r.path.name, "taken", "Another agent took a path, which this one takes back once it's free",
			"path", r.path.name, "by", shown(holder))
	}
	r.path.lost, r.path.holder = true, holder
}
