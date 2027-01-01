package agent

import (
	"bytes"
	"context"
	"log/slog"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"

	"github.com/pambrose/prometheus-proxy/go/internal/pb"
)

// held is the notice that another agent took "metrics", and free the one that no agent serves it any more.
func held(holder string) *pb.PathNotice {
	return &pb.PathNotice{Path: "metrics", HeldByAgentId: "8", HeldByAgentName: holder}
}

func free() *pb.PathNotice { return &pb.PathNotice{Path: "metrics"} }

// takeOver is what a proxy does when another agent takes "metrics": it tells the agent, and refuses it the path, saying
// each time who has it.
func (p *fakeProxy) takeOver(holder string) {
	p.change(func() {
		p.pathCause = func(string) pb.PathRejectionCause {
			p.notices <- held(holder)
			return pb.PathRejectionCause_HELD_BY_ANOTHER_AGENT
		}
	})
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
	at := map[bool][]call{}
	for _, c := range registrations {
		reclaim := c.message.(*pb.RegisterPathRequest).GetReclaim()
		at[reclaim] = append(at[reclaim], c)
	}
	wantTimes(t, "registrations that take the path", at[false], taking...)
	wantTimes(t, "reclaims", at[true], reclaiming...)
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
		elapse(800 * second)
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
		elapse(800 * second)
		wantReclaims(t, proxy.seen(registerPath), []time.Duration{0}, retryTimes...)
		if warnings := strings.Count(a.logged.String(), "Another agent took"); warnings != 1 {
			t.Errorf("warned %d times of one takeover: %s", warnings, a.logged)
		}
	})
}

// Unlike a failure that repeats, each takeover is news, as when a deploy is rolled back and tried again.
func TestEachTakeoverIsWarnedOf(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		defer a.stop()
		for range 2 {
			proxy.takeOver("orders-2")
			elapse(second)
			proxy.leave()
			elapse(second)
		}
		if warnings := strings.Count(a.logged.String(), "level=WARN msg=\"Another agent took"); warnings != 2 {
			t.Errorf("warned %d times of 2 takeovers: %s", warnings, a.logged)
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

// turnAway is what an agent sees of a proxy that goes down, until welcome.
func (p *fakeProxy) turnAway() {
	p.change(func() { p.refusal = "going down" })
	p.end(readRequests, nil)
}

func (p *fakeProxy) welcome() { p.change(func() { p.refusal = "" }) }

// What one proxy says of a path says nothing of another, where the agent that took it may still serve it.
func TestAPathLostAtOneProxyIsNotTakenBackThereOnceAnotherGivesIt(t *testing.T) {
	for name, test := range map[string]struct {
		cause      pb.PathRejectionCause // Why the other refuses it at first
		reclaiming []time.Duration
	}{
		"at once":      {accepted, []time.Duration{7 * second}},
		"after a wait": {pb.PathRejectionCause_PATH_FULL, []time.Duration{7 * second, 17 * second}},
	} {
		t.Run(name, func(t *testing.T) {
			onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
				next := startFakeProxy(t, network, secondProxy)
				next.answerPaths(test.cause)
				a := start(t, network, func(c *Config) { c.Proxies = []string{firstProxy, secondProxy} })
				defer a.stop()
				elapse(4 * second)
				proxy.takeOver("orders-2")
				proxy.turnAway()
				elapse(3 * second)
				next.answerPaths(accepted)
				elapse(11 * second)
				wantReclaims(t, next.seen(registerPath), nil, test.reclaiming...)
				proxy.welcome()
				next.end(readRequests, nil)
				wantReclaims(t, proxy.seen(registerPath), []time.Duration{0}, 18*second)
				if !a.Connected() || a.ProxyEndpoint() != firstProxy {
					t.Errorf("connected %t, to %s, want the first proxy again", a.Connected(), a.ProxyEndpoint())
				}
			})
		})
	}
}

// The first giving the path back doesn't make it the agent's at the second.
func TestAPathLostAtTwoProxiesIsReclaimedUntilEachGivesIt(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		next := startFakeProxy(t, network, secondProxy)
		a := start(t, network, func(c *Config) { c.Proxies = []string{firstProxy, secondProxy} })
		defer a.stop()
		elapse(4 * second)
		proxy.takeOver("orders-2")
		proxy.turnAway()
		elapse(3 * second)
		next.takeOver("orders-2")
		proxy.answerPaths(accepted)
		proxy.welcome()
		next.end(readRequests, nil)
		elapse(4 * second)
		next.answerPaths(accepted)
		proxy.turnAway()
		elapse(5 * second)
		wantReclaims(t, next.seen(registerPath), nil, 7*second, 16*second)

		// It's the agent's again at both, so the next connection takes it as any path
		proxy.welcome()
		next.end(readRequests, nil)
		elapse(3 * second)
		wantReclaims(t, proxy.seen(registerPath), []time.Duration{0, 19 * second}, 10*second)
	})
}

// A proxy refuses a reclaim so, as of a path lost at another proxy, and the connection can end before the agent reads
// the notice of who has the path.
func TestAPathRefusedAsAnotherAgentsIsLost(t *testing.T) {
	for name, test := range map[string]struct {
		cause      pb.PathRejectionCause // Why the proxy refuses it at first
		taking     []time.Duration
		reclaiming []time.Duration
	}{
		"at once": {
			pb.PathRejectionCause_HELD_BY_ANOTHER_AGENT, []time.Duration{0}, []time.Duration{10 * second, 15 * second},
		},
		"after a wait": {
			pb.PathRejectionCause_PATH_FULL, []time.Duration{0, 10 * second}, []time.Duration{15 * second},
		},
	} {
		t.Run(name, func(t *testing.T) {
			onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
				proxy.answerPaths(test.cause)
				a := start(t, network, nil)
				defer a.stop()
				elapse(5 * second)
				proxy.answerPaths(pb.PathRejectionCause_HELD_BY_ANOTHER_AGENT)
				elapse(10 * second)
				proxy.end(readRequests, nil)
				wantReclaims(t, proxy.seen(registerPath), test.taking, test.reclaiming...)
			})
		})
	}
}

// A program that runs its agent again, as one elected leader again does, starts it afresh, and the last agent to start
// has the path.
func TestAnAgentRunAgainTakesItsPaths(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		proxy.takeOver("orders-2")
		elapse(second)
		a.stop()
		proxy.answerPaths(accepted)
		ctx, cancel := context.WithCancel(t.Context())
		a.cancel = cancel
		go func() { a.ended <- a.Run(ctx) }()
		defer a.stop()
		wantReclaims(t, proxy.seen(registerPath), []time.Duration{0, second})
	})
}

// The proxy says only once that a path is free, so a call that fails then mustn't leave the path to a wait that has
// grown to 5 minutes.
func TestAFreePathIsSoonAskedForAgain(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		defer a.stop()
		proxy.takeOver("orders-2")
		elapse(800 * second)
		proxy.failPaths(status.Error(codes.Internal, "no"))
		proxy.leave()
		elapse(second)
		proxy.failPaths(nil)
		elapse(800 * second)
		want := append(slices.Clone(retryTimes), 800*second, 810*second)
		wantReclaims(t, proxy.seen(registerPath), []time.Duration{0}, want...)
	})
}

// The proxy also tells an agent it refused a path once no agent serves the path. The agent never had it, so it doesn't
// say that another agent took it.
func TestARefusedPathIsRegisteredOnceItIsFree(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		proxy.answerPaths(pb.PathRejectionCause_HELD_BY_ANOTHER_IDENTITY)
		a := start(t, network, nil)
		defer a.stop()
		elapse(800 * second)
		proxy.leave()
		elapse(800 * second)
		wantReclaims(t, proxy.seen(registerPath), append([]time.Duration{0}, retryTimes...), 800*second)
		if log := a.logged.String(); strings.Contains(log, "Another agent took") {
			t.Errorf("the log says another agent took the path: %s", log)
		}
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
		elapse(800 * second)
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
		elapse(800 * second)
		wantReclaims(t, proxy.seen(registerPath), []time.Duration{0}, 4*second, 16*second)
	})
}

func TestAProxyWithNoPathNoticesKeepsItsAgent(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		proxy.unknown = readPathNotices
		proxy.keepalive = 30_000
		a := start(t, network, nil)
		defer a.stop()
		for range 27 {
			elapse(30 * second)
			proxy.requests <- &pb.ScrapeRequest{Keepalive: true}
		}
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
		elapse(800 * second)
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
			elapse(800 * second)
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
		proxy.failPaths(status.Error(codes.Internal, "no"))
		proxy.leave()
		elapse(5 * second)
		proxy.failPaths(nil)
		elapse(800 * second)
		wantTimes(t, "agents", proxy.seen(registerAgent), 0)
		wantReclaims(t, proxy.seen(registerPath), []time.Duration{0}, 0, 10*second)
	})
}

// The proxy refuses every call of an agent it no longer knows, as when it drops the agent before the agent reads that
// its streams have ended. That's the connection's end, and no word on the path.
func TestAProxyThatNoLongerKnowsTheAgentHasNotRefusedItsPath(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		next := startFakeProxy(t, network, secondProxy)
		a := start(t, network, func(c *Config) { c.Proxies = []string{firstProxy, secondProxy} })
		defer a.stop()
		elapse(4 * second)
		proxy.answerPaths(pb.PathRejectionCause_INVALID_AGENT)
		proxy.notices <- free()
		elapse(second)
		if strings.Contains(a.logged.String(), "refused a path") {
			t.Errorf("the log says the proxy refused the path: %s", a.logged)
		}
		proxy.answerPaths(accepted)
		proxy.end(readRequests, nil)
		elapse(4 * second)
		if !a.Connected() || a.ProxyEndpoint() != firstProxy || len(next.seen(connectAgent)) != 0 {
			t.Errorf("connected %t, to %s, want the first proxy again", a.Connected(), a.ProxyEndpoint())
		}
		wantReclaims(t, proxy.seen(registerPath), []time.Duration{0}, 4*second, 5*second)
	})
}

// An agent can lose every path at once, as in a deploy, and the proxy takes only so many of its calls at a time.
func TestPathsDueTogetherAreAskedForAFewAtATime(t *testing.T) {
	const paths = 50
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		proxy.answerPaths(pb.PathRejectionCause_HELD_BY_ANOTHER_AGENT)
		a := start(t, network, withPaths(paths))
		defer a.stop()
		answer := make(chan struct{})
		proxy.change(func() { proxy.pathError = func(string) error { <-answer; return nil } })
		elapse(10 * second)
		if asked := len(proxy.seen(registerPath)) - paths; asked != maxAskedAtOnce {
			t.Errorf("asked for %d at once, want %d", asked, maxAskedAtOnce)
		}
		close(answer)
		if asked := len(proxy.seen(registerPath)) - paths; asked != paths {
			t.Errorf("then asked for %d in all, want %d", asked, paths)
		}
	})
}

// A JSON handler shows a value of the enum as its number, which means nothing to whoever reads the log.
func TestTheLogNamesWhyAPathWasRefused(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		var logged bytes.Buffer
		proxy.answerPaths(pb.PathRejectionCause_PATH_FULL)
		a := start(t, network, func(c *Config) {
			c.Logger = slog.New(slog.NewJSONHandler(&logged, &slog.HandlerOptions{Level: slog.LevelDebug}))
		})
		proxy.answerPaths(pb.PathRejectionCause_PATH_BUDGET_FULL)
		elapse(pathRetryWait)
		proxy.answerPaths(pb.PathRejectionCause_INVALID_PATH)
		elapse(pathRetryWait)
		a.stop()
		for message, cause := range map[string]string{
			"The proxy refused a path":                                             "PATH_FULL",
			"The agent still waits for a path":                                     "PATH_BUDGET_FULL",
			"The proxy refused a path, which isn't tried again on this connection": "INVALID_PATH",
		} {
			want := `"msg":"` + message + `","path":"metrics","cause":"` + cause + `"`
			if !strings.Contains(logged.String(), want) {
				t.Errorf("%s isn't in the log: %s", want, &logged)
			}
		}
	})
}

func TestAnotherAgentsNameCannotFloodTheLog(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		defer a.stop()
		proxy.takeOver(strings.Repeat("x", 100_000))
		elapse(second)
		if !strings.Contains(a.logged.String(), "by=xxx") || a.logged.Len() > 5_000 {
			t.Errorf("got %d bytes of log: %.300s", a.logged.Len(), a.logged)
		}
	})
}

// Over a slow link, an agent with thousands of paths took minutes to connect when it asked for one after another.
func TestAnAgentAsksForSeveralPathsAtOnceAsItConnects(t *testing.T) {
	const paths = 50
	for name, test := range map[string]struct {
		failure       error
		asked, warned int
	}{
		"accepted": {nil, paths, 0},
		// The first failure ends the attempt, and is what the log gives as the reason
		"failing": {status.Error(codes.Internal, "no"), maxAskedAtOnce, 1},
	} {
		t.Run(name, func(t *testing.T) {
			onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
				answer := make(chan struct{})
				proxy.pathError = func(string) error { <-answer; return test.failure }
				a := start(t, network, withPaths(paths))
				defer a.stop()
				if asked := len(proxy.seen(registerPath)); asked != maxAskedAtOnce || a.Connected() {
					t.Errorf("asked for %d at once, want %d; connected %t", asked, maxAskedAtOnce, a.Connected())
				}
				close(answer)
				if asked := len(proxy.seen(registerPath)); asked != test.asked || a.Connected() != (test.failure == nil) {
					t.Errorf("asked for %d in all, want %d; connected %t", asked, test.asked, a.Connected())
				}
				log := a.logged.String()
				said := strings.Count(log, "registerPath: rpc error: code = Internal desc = no")
				if warned := strings.Count(log, "WARN"); warned != test.warned || said != test.warned {
					t.Errorf("the log has %d warnings, %d of them the reason: %s", warned, said, log)
				}
			})
		})
	}
}

// One the proxy never answers ends only at its deadline, and the agent would connect again only then.
func TestAPathThatFailsAsTheAgentConnectsEndsTheOthers(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		held := make(chan struct{})
		defer close(held)
		proxy.pathError = func(path string) error {
			if path == "p0" {
				return status.Error(codes.Unavailable, "gone")
			}
			<-held
			return nil
		}
		a := start(t, network, withPaths(3))
		defer a.stop()
		elapse(3 * second)
		wantTimes(t, "registrations", proxy.seen(registerAgent), 0, 3*second)
	})
}

// withPaths gives an agent this many paths in all.
func withPaths(paths int) func(*Config) {
	return func(c *Config) {
		for n := range paths - len(c.Paths) {
			c.Paths = append(c.Paths, Path{Path: "p" + strconv.Itoa(n), Handler: http.HandlerFunc(noMetrics)})
		}
	}
}
