package agent

import (
	"net/http"
	"slices"
	"strings"
	"testing"
	"time"

	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"

	"github.com/pambrose/prometheus-proxy/go/internal/pb"
)

const accepted = pb.PathRejectionCause_REJECTION_CAUSE_UNSPECIFIED

// held is the notice that another agent took "metrics", and free the one that no agent serves it any more.
func held(holder string) *pb.PathNotice {
	return &pb.PathNotice{Path: "metrics", HeldByAgentId: "8", HeldByAgentName: holder}
}

func free() *pb.PathNotice { return &pb.PathNotice{Path: "metrics"} }

// answerPaths has the proxy answer each registration from now on with cause, as one that accepts them or refuses them.
func (p *fakeProxy) answerPaths(cause pb.PathRejectionCause) {
	p.change(func() { p.pathCause = func(string) pb.PathRejectionCause { return cause } })
}

// takeOver is what a proxy does when another agent takes "metrics": it tells the agent, and refuses it the path.
func (p *fakeProxy) takeOver(holder string) {
	p.answerPaths(pb.PathRejectionCause_HELD_BY_ANOTHER_AGENT)
	p.notices <- held(holder)
}

// leave is what a proxy does when that agent leaves.
func (p *fakeProxy) leave() {
	p.answerPaths(accepted)
	p.notices <- free()
}

// wantReclaims checks when the agent registered a path, and that each time but those in taking it asked for it only if
// no other agent serves it.
func wantReclaims(t *testing.T, registrations []call, taking []time.Duration, reclaiming ...time.Duration) {
	t.Helper()
	at := map[bool][]time.Duration{}
	for _, c := range registrations {
		reclaim := c.message.(*pb.RegisterPathRequest).GetReclaim()
		at[reclaim] = append(at[reclaim], c.at)
	}
	if !slices.Equal(at[false], taking) || !slices.Equal(at[true], reclaiming) {
		t.Errorf("took the path at %v, want %v, and reclaimed it at %v, want %v", at[false], taking, at[true], reclaiming)
	}
}

func TestAPathAnotherAgentTookIsTakenBackOnceItIsFree(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		defer a.stop()
		elapse(4 * second)
		proxy.takeOver("orders-2")
		elapse(16 * second)
		if said := `path=metrics by=orders-2`; !strings.Contains(a.logged.String(), said) {
			t.Errorf("the log doesn't say %q: %s", said, a.logged)
		}
		proxy.leave()
		elapse(time.Hour)
		// Tried 10 seconds after it was lost, then at once when it's free, and not again
		wantReclaims(t, proxy.seen(registerPath), []time.Duration{0}, 14*second, 20*second)
		if len(proxy.seen(registerAgent)) != 1 || !a.Connected() {
			t.Error("the connection ended, though the agent waits for its path")
		}
	})
}

// The proxy says nothing to an agent past the most that may wait for a path, so the agent asks now and then too.
func TestAPathStillHeldIsAskedForLessAndLessOften(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		defer a.stop()
		proxy.takeOver("orders-2")
		var want []time.Duration
		for _, at := range []int{10, 20, 40, 80, 160, 320, 620} {
			want = append(want, time.Duration(at)*second)
		}
		// The proxy says who has the path each time it refuses it
		for range 800 {
			before := len(proxy.seen(registerPath))
			elapse(second)
			if len(proxy.seen(registerPath)) > before {
				proxy.notices <- held("orders-2")
			}
		}
		wantReclaims(t, proxy.seen(registerPath), []time.Duration{0}, want...)
		if warnings := strings.Count(a.logged.String(), "Another agent took"); warnings != 1 {
			t.Errorf("warned %d times of one takeover: %s", warnings, a.logged)
		}
	})
}

// Registered as any path is, a lost one would be taken from the agent that serves it at each reconnect, and the two
// would swap it for as long as both run.
func TestAReconnectDoesNotTakeAPathBack(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		defer a.stop()
		elapse(4 * second)
		proxy.takeOver("orders-2")
		elapse(second)
		proxy.end(readRequests, nil)
		elapse(second)
		wantReclaims(t, proxy.seen(registerPath), []time.Duration{0}, 5*second)
		if !a.Connected() {
			t.Error("not connected, though the agent waits for its path")
		}
		proxy.leave()
		elapse(4 * second)
		wantReclaims(t, proxy.seen(registerPath), []time.Duration{0}, 5*second, 6*second)

		// It's the agent's again, so the next connection takes it as any path
		proxy.end(readRequests, nil)
		wantReclaims(t, proxy.seen(registerPath), []time.Duration{0, 10 * second}, 5*second, 6*second)
	})
}

// The proxy keeps only the last notice of a path that the agent hasn't read, so an agent that took a path and left can
// be news only by its leaving.
func TestAPathLostAndFreedAtOnceIsTakenBack(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		defer a.stop()
		elapse(4 * second)
		proxy.leave()
		elapse(time.Hour)
		wantReclaims(t, proxy.seen(registerPath), []time.Duration{0}, 4*second)
	})
}

// The proxy's answer and its notices come on different streams, so a path can be lost again before the agent has read
// that it got it back.
func TestAPathLostBeforeItsRegistrationIsAnsweredIsStillLost(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		defer a.stop()
		elapse(4 * second)
		answer := make(chan struct{})
		proxy.change(func() { proxy.pathError = func(string) error { <-answer; return nil } })
		proxy.leave()
		elapse(second)
		proxy.notices <- held("orders-3")
		elapse(second)
		close(answer)
		elapse(time.Hour)
		wantReclaims(t, proxy.seen(registerPath), []time.Duration{0}, 4*second, 16*second)
	})
}

func TestAProxyWithNoPathNoticesKeepsItsAgent(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		proxy.noNotices = true
		a := start(t, network, nil)
		defer a.stop()
		elapse(time.Hour)
		wantTimes(t, "registrations", proxy.seen(registerAgent), 0)
		wantTimes(t, "streams", proxy.seen(readPathNotices), 0)
	})
}

// A notice with no path is the stream's keepalive.
func TestANoticeOfNoPathOfTheAgentsIsIgnored(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		defer a.stop()
		said := a.logged.String()
		proxy.notices <- &pb.PathNotice{}
		proxy.notices <- &pb.PathNotice{Path: "other", HeldByAgentId: "8", HeldByAgentName: "orders-2"}
		elapse(time.Hour)
		wantReclaims(t, proxy.seen(registerPath), []time.Duration{0})
		if a.logged.String() != said {
			t.Errorf("the log says more: %s", a.logged)
		}
	})
}

func TestALostPathRefusedForGood(t *testing.T) {
	lose := func(t *testing.T, network *fakeNet, proxy *fakeProxy, change func(*Config)) *running {
		a := start(t, network, change)
		proxy.takeOver("orders-2")
		elapse(second)
		proxy.answerPaths(pb.PathRejectionCause_NOT_AUTHORIZED)
		proxy.notices <- free()
		elapse(second)
		return a
	}
	t.Run("isn't asked for again on the connection", func(t *testing.T) {
		onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
			a := lose(t, network, proxy, func(c *Config) {
				c.Paths = append(c.Paths, Path{Path: "other", Handler: http.HandlerFunc(noMetrics)})
			})
			defer a.stop()
			proxy.notices <- free()
			elapse(time.Hour)
			wantReclaims(t, proxy.seen(registerPath), []time.Duration{0, 0}, second)
			wantTimes(t, "registrations", proxy.seen(registerAgent), 0)
		})
	})
	t.Run("leaves an agent with no other its next proxy", func(t *testing.T) {
		onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
			next := startFakeProxy(t, network, secondProxy)
			a := lose(t, network, proxy, func(c *Config) { c.Proxies = []string{firstProxy, secondProxy} })
			defer a.stop()
			elapse(3 * second)
			if !a.Connected() || a.ProxyEndpoint() != secondProxy {
				t.Errorf("connected %t, to %s", a.Connected(), a.ProxyEndpoint())
			}
			// An agent may serve the path there too
			wantReclaims(t, next.seen(registerPath), nil, 3*second)
		})
	})
}

// A call that fails says nothing of who has the path.
func TestAReclaimThatFailsIsTriedAgain(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		defer a.stop()
		proxy.change(func() { proxy.pathError = func(string) error { return status.Error(codes.Internal, "no") } })
		proxy.leave()
		elapse(5 * second)
		proxy.change(func() { proxy.pathError = func(string) error { return nil } })
		elapse(time.Hour)
		wantTimes(t, "agents", proxy.seen(registerAgent), 0)
		wantReclaims(t, proxy.seen(registerPath), []time.Duration{0}, 0, 10*second)
	})
}

func TestStoppingWhileAPathIsLostIsPrompt(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		proxy.takeOver("orders-2")
		elapse(second)
		a.stop()
	})
}

func TestAnotherAgentsNameCannotFloodTheLog(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		defer a.stop()
		proxy.takeOver(strings.Repeat("x", 100_000))
		elapse(second)
		if a.logged.Len() > 5_000 {
			t.Errorf("the log is %d bytes", a.logged.Len())
		}
	})
}
