package agent

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"math"
	"net"
	"net/http"
	"net/http/httptest"
	"runtime"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials"
	"google.golang.org/grpc/encoding"
	"google.golang.org/grpc/encoding/proto"
	"google.golang.org/grpc/mem"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"

	"github.com/pambrose/prometheus-proxy/go/internal/pb"
)

const second = time.Second

func serveUp(w http.ResponseWriter, _ *http.Request) { _, _ = io.WriteString(w, "up 1\n") }

// running is an agent under test, on a network of its own.
type running struct {
	*Agent
	t      *testing.T
	logged *bytes.Buffer
	cancel context.CancelFunc
	ended  chan error
}

// newAgent returns the agent New does, with options besides its own.
func newAgent(t *testing.T, config Config, options ...grpc.DialOption) *Agent {
	t.Helper()
	a, err := New(config)
	if err != nil {
		t.Fatal(err)
	}
	a.dialOptions = append(a.dialOptions, options...)
	return a
}

// start runs an agent on network, serving "up" at the path "metrics" unless change says otherwise.
func start(t *testing.T, network *fakeNet, change func(*Config)) *running {
	t.Helper()
	logged := &bytes.Buffer{}
	config := Config{
		Name:    "orders",
		Proxies: []string{firstProxy},
		Paths:   []Path{{Path: "metrics", Handler: http.HandlerFunc(serveUp)}},
		Logger:  slog.New(slog.NewTextHandler(logged, nil)),
	}
	if change != nil {
		change(&config)
	}
	a := newAgent(t, config, grpc.WithContextDialer(network.dial))
	ctx, cancel := context.WithCancel(t.Context())
	r := &running{Agent: a, t: t, logged: logged, cancel: cancel, ended: make(chan error, 1)}
	go func() { r.ended <- a.Run(ctx) }()
	synctest.Wait()
	return r
}

// stop stops the agent, which has to end at once, and with it every goroutine it started: synctest fails a test that
// leaves one.
func (r *running) stop() {
	r.t.Helper()
	stopped := time.Now()
	r.cancel()
	if err := <-r.ended; err != nil {
		r.t.Errorf("Run returned %v", err)
	}
	if took := time.Since(stopped); took != 0 {
		r.t.Errorf("Run took %v to return", took)
	}
	if r.Connected() {
		r.t.Error("the agent is stopped, and says it's connected")
	}
}

func times(calls []call) []time.Duration {
	var at []time.Duration
	for _, c := range calls {
		at = append(at, c.at)
	}
	return at
}

// onNetwork runs a test in a bubble, with a proxy at firstProxy, which is stopped once it's done.
func onNetwork(
	t *testing.T, test func(t *testing.T, network *fakeNet, proxy *fakeProxy), options ...grpc.ServerOption,
) {
	t.Helper()
	synctest.Test(t, func(t *testing.T) {
		network := newFakeNet()
		proxy := startFakeProxy(t, network, firstProxy, options...)
		test(t, network, proxy)
	})
}

func wantTimes(t *testing.T, what string, got []call, want ...time.Duration) {
	t.Helper()
	if !slices.Equal(times(got), want) {
		t.Errorf("%s: got %v, want %v", what, times(got), want)
	}
}

func TestTheAgentSaysWhoItIs(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, func(c *Config) {
			c.Proxies = []string{firstProxy, secondProxy}
			c.Token = "secret"
			c.Consolidated = true
			c.Paths = append(c.Paths, Path{
				Path: "/other", Handler: http.HandlerFunc(noMetrics), Labels: map[string]string{"team": "a"},
			})
		})
		defer a.stop()

		agent := proxy.seen(registerAgent)[0].message.(*pb.RegisterAgentRequest)
		if agent.GetAgentId() != "7" || agent.GetAgentName() != "orders" || agent.GetHostName() == "" ||
			agent.GetLaunchId() == "" || !agent.GetConsolidated() || !agent.GetStreamKeepalives() ||
			!slices.Equal(agent.GetProxyEndpoints(), []string{firstProxy, secondProxy}) || agent.GetCurrentEndpointIndex() != 0 {
			t.Errorf("got %v", agent)
		}
		// It reads path notices, and has no dashboard, so the proxy mustn't take it to
		if !agent.GetPathNotices() || agent.GetDashboardRelay() {
			t.Errorf("the agent doesn't offer what it does: %v", agent)
		}
		paths := map[string]*pb.RegisterPathRequest{}
		for _, c := range proxy.seen(registerPath) {
			path := c.message.(*pb.RegisterPathRequest)
			paths[path.GetPath()] = path
		}
		other := paths["other"]
		if len(paths) != 2 || paths["metrics"] == nil || other.GetAgentId() != "7" ||
			other.GetLabels() != `{"team":"a"}` || other.GetPathSource() != "STATIC" ||
			other.GetTargetUrl() != "in-process" || other.GetReclaim() {
			t.Errorf("got %v", paths)
		}
		for _, stream := range []string{readRequests, readPathNotices} {
			opened := proxy.seen(stream)
			if len(opened) != 1 || opened[0].message.(*pb.AgentInfo).GetAgentId() != "7" {
				t.Errorf("%s: got %v", stream, opened)
			}
		}

		elapse(6 * second)
		for _, name := range []string{
			connectAgent, registerAgent, registerPath, readRequests, readPathNotices, sendHeartBeat,
		} {
			for _, c := range proxy.seen(name) {
				if got := c.metadata.Get(pb.AgentTokenHeader); !slices.Equal(got, []string{"secret"}) {
					t.Errorf("%s has the token %q", name, got)
				}
			}
		}
		if !a.Connected() || a.ProxyEndpoint() != firstProxy {
			t.Errorf("connected: %t, to %s", a.Connected(), a.ProxyEndpoint())
		}
		if strings.Contains(a.logged.String(), "secret") {
			t.Errorf("the log has the token: %s", a.logged)
		}
	})
}

// A message with a string that isn't UTF-8 can't be sent, so the agent would never register.
func TestANameThatIsNotUTF8StillRegisters(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, func(c *Config) { c.Name = "caf\xe9" })
		defer a.stop()
		agents := proxy.seen(registerAgent)
		if len(agents) != 1 {
			t.Fatalf("the agent didn't register: %s", a.logged)
		}
		if got := agents[0].message.(*pb.RegisterAgentRequest).GetAgentName(); got != "caf?" {
			t.Errorf("registered as %q", got)
		}
	})
}

// A proxy whose transport filter is off, as behind nginx, takes another call to connect, and refuses the one for a proxy
// whose filter is on.
func TestTheAgentFindsOutWhetherAProxysTransportFilterIsOff(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		proxy.filterOff = true
		a := start(t, network, nil)
		defer a.stop()
		got := proxy.seen(registerAgent)
		if len(got) != 1 || got[0].message.(*pb.RegisterAgentRequest).GetAgentId() != "7" {
			t.Fatalf("got %v, want one registration as the ID in the answer", got)
		}
		// It remembers, since a proxy logs and counts each call it refuses
		elapse(4 * second)
		proxy.end(readRequests, nil)
		wantTimes(t, "registrations", proxy.seen(registerAgent), 0, 4*second)
		wantTimes(t, "refused calls", proxy.seen(connectAgent), 0)
		// Until the proxy restarts with its filter on
		proxy.change(func() { proxy.filterOff = false })
		elapse(4 * second)
		proxy.end(readRequests, nil)
		wantTimes(t, "registrations", proxy.seen(registerAgent), 0, 4*second, 8*second)
		if got := network.dialed(); got != 3 {
			t.Errorf("dialed %d times, want 3: both calls go on one connection", got)
		}
		if strings.Contains(a.logged.String(), "the filter is") {
			t.Errorf("the log has a refusal the agent got past: %s", a.logged)
		}
	})
}

func TestAConnectRefusedForAnotherReasonIsNotMadeTheOtherWay(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		proxy.connectError = status.Error(codes.Unauthenticated, "a bad token")
		a := start(t, network, nil)
		defer a.stop()
		elapse(3 * second)
		wantTimes(t, "calls to connect", proxy.seen(connectAgent), 0, 3*second)
		if got := proxy.seen(connectAgentNoFilt); len(got) != 0 {
			t.Errorf("the agent also made the other call %d times", len(got))
		}
	})
}

func TestTheAgentFailsOverBetweenProxiesWithTheFilterOnAndOff(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, first *fakeProxy) {
		second := startFakeProxy(t, network, secondProxy)
		second.filterOff = true
		first.refusal = "not welcome"
		a := start(t, network, func(c *Config) { c.Proxies = []string{firstProxy, secondProxy} })
		defer a.stop()
		elapse(3 * time.Second)
		if !a.Connected() || a.ProxyEndpoint() != secondProxy {
			t.Errorf("connected: %t, to %s, want the second", a.Connected(), a.ProxyEndpoint())
		}
		if len(first.seen(connectAgentNoFilt)) != 0 || len(second.seen(connectAgentNoFilt)) != 1 {
			t.Error("the agent made a call it had no reason to")
		}
	})
}

func TestAnAgentIDTheAgentCannotTakeFailsTheAttempt(t *testing.T) {
	for name, id := range map[string]string{
		"blank": " ", "missing": "", "too long": strings.Repeat("7", 65), "two lines": "7\n8", "formatting": "7\u202e8",
	} {
		t.Run(name, func(t *testing.T) {
			onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
				// Where the ID comes in a message, which can hold any of these; a header can't
				proxy.agentID, proxy.filterOff = id, true
				a := start(t, network, nil)
				defer a.stop()
				if got := proxy.seen(registerAgent); len(got) != 0 {
					t.Errorf("registered as %v", got)
				}
				proxy.change(func() { proxy.agentID = strings.Repeat("7", 64) })
				elapse(3 * second)
				if len(proxy.seen(registerAgent)) != 1 {
					t.Error("didn't try again")
				}
			})
		})
	}
}

func TestScrapesAreAnswered(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		large := randomBytes(chunkSize * 2)
		a := start(t, network, func(c *Config) {
			c.Paths = append(c.Paths, Path{Path: "large", Handler: http.HandlerFunc(
				func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write(large) },
			)})
		})
		defer a.stop()

		proxy.requests <- &pb.ScrapeRequest{Keepalive: true}
		proxy.requests <- &pb.ScrapeRequest{ScrapeId: 41, Path: "metrics"}
		proxy.requests <- &pb.ScrapeRequest{ScrapeId: 42, Path: "large"}

		answers := proxy.seen(writeResponses)
		if len(answers) != 1 {
			t.Fatalf("got %d answers, want one: a keepalive is no scrape, and a large body goes on the other stream", len(answers))
		}
		answer := answers[0].message.(*pb.ScrapeResponse)
		if answer.GetScrapeId() != 41 || answer.GetAgentId() != "7" || answer.GetContentAsText() != "up 1\n" {
			t.Errorf("got %v", answer)
		}
		var zipped []byte
		parts := proxy.seen(writeChunks)
		for _, part := range parts {
			zipped = append(zipped, part.message.(*pb.ChunkedScrapeResponse).GetChunk().GetChunkBytes()...)
		}
		header := parts[0].message.(*pb.ChunkedScrapeResponse).GetHeader()
		if header.GetHeaderScrapeId() != 42 || header.GetHeaderAgentId() != "7" || !bytes.Equal(unzipped(t, zipped), large) {
			t.Errorf("got the header %v and %d bytes", header, len(zipped))
		}
	})
}

// gRPC sends the metadata in a context with every call made with it, to whatever server, so a handler that calls one with
// its request's context would send it the agent's token. Nor does the proxy get the metadata of the program's.
func TestTheTokenGoesOnlyToTheProxy(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		type key struct{}
		var sent metadata.MD
		var value any
		a := newAgent(t, Config{Token: "secret", Proxies: []string{firstProxy}, Paths: []Path{{
			Path: "metrics", Handler: http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
				sent, _ = metadata.FromOutgoingContext(r.Context())
				value = r.Context().Value(key{})
			}),
		}}}, grpc.WithContextDialer(network.dial))
		ctx, cancel := context.WithTimeout(context.WithValue(t.Context(), key{}, "the program's"), second)
		defer cancel()
		ctx = metadata.AppendToOutgoingContext(ctx, "agent-token", "the program's", "authorization", "the program's")
		proxy.requests <- &pb.ScrapeRequest{ScrapeId: 1, Path: "metrics"}
		if err := a.Run(ctx); err != nil {
			t.Fatal(err)
		}
		if value != "the program's" {
			t.Errorf("the handler's context isn't Run's: %v", value)
		}
		if got := sent.Get(pb.AgentTokenHeader); slices.Contains(got, "secret") {
			t.Errorf("a call the handler makes would send %v", got)
		}
		if got := proxy.seen(registerAgent)[0]; !slices.Equal(got.metadata.Get(pb.AgentTokenHeader), []string{"secret"}) ||
			len(got.metadata.Get("authorization")) != 0 {
			t.Errorf("the proxy got %v", got.metadata)
		}
	})
}

// A scrape's time runs from when the agent takes it off the stream, so one left there behind a full queue would have all
// of it again, and hold up the others for as long.
func TestScrapesThatTimeOutWaitingHoldNoneUp(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, func(c *Config) {
			c.MaxConcurrentScrapes = 1
			c.Paths = append(c.Paths, Path{Path: "hangs", Handler: http.HandlerFunc(
				func(_ http.ResponseWriter, r *http.Request) { <-r.Context().Done() },
			)})
		})
		defer a.stop()
		for id := range 500 {
			proxy.requests <- &pb.ScrapeRequest{ScrapeId: int64(id), Path: "hangs", ScrapeTimeoutMillis: 1000}
		}
		proxy.requests <- &pb.ScrapeRequest{ScrapeId: 500, Path: "metrics"}
		elapse(10 * second)
		answers := proxy.seen(writeResponses)
		last := answers[len(answers)-1]
		if id := last.message.(*pb.ScrapeResponse).GetScrapeId(); id != 500 || last.at != second {
			t.Errorf("the last of %d answers was to scrape %d, after %v, want 500, after 1s", len(answers), id, last.at)
		}
	})
}

func TestOnlySoManyScrapesRunAtOnce(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		var now, most atomic.Int32
		a := start(t, network, func(c *Config) {
			c.MaxConcurrentScrapes = 3
			c.Paths[0].Handler = http.HandlerFunc(func(http.ResponseWriter, *http.Request) {
				most.Store(max(most.Load(), now.Add(1)))
				time.Sleep(second)
				now.Add(-1)
			})
		})
		defer a.stop()
		for id := range 7 {
			proxy.requests <- &pb.ScrapeRequest{ScrapeId: int64(id), Path: "metrics"}
		}
		elapse(3 * second)
		wantTimes(t, "answers", proxy.seen(writeResponses), second, second, second, 2*second, 2*second, 2*second, 3*second)
		if most.Load() != 3 {
			t.Errorf("%d ran at once", most.Load())
		}
	})
}

// Every connection once started as many goroutines as the limit, so one as good as none took all the memory. The first of
// these limits is large enough to show it, and small enough to do no harm.
func TestTheLimitOnScrapesAtOnceCostsNothingByItself(t *testing.T) {
	for _, limit := range []int{10_000, math.MaxInt} {
		onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
			before := runtime.NumGoroutine()
			a := start(t, network, func(c *Config) { c.MaxConcurrentScrapes = limit })
			defer a.stop()
			if started := runtime.NumGoroutine() - before; started > 100 {
				t.Fatalf("a limit of %d started %d goroutines", limit, started)
			}
			proxy.requests <- &pb.ScrapeRequest{ScrapeId: 1, Path: "metrics"}
			wantTimes(t, "answers", proxy.seen(writeResponses), 0)
		})
		if t.Failed() {
			return
		}
	}
}

func TestEachResponseStreamSendsKeepalivesWhenQuiet(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		proxy.keepalive = 10_000
		a := start(t, network, nil)
		defer a.stop()
		elapse(14 * second)
		proxy.requests <- &pb.ScrapeRequest{ScrapeId: 1, Path: "metrics"}
		elapse(17 * second)

		answers := proxy.seen(writeResponses)
		wantTimes(t, "responses", answers, 10*second, 14*second, 24*second)
		for i, want := range []bool{true, false, true} {
			if got := answers[i].message.(*pb.ScrapeResponse); got.GetKeepalive() != want {
				t.Errorf("message %d: %v", i, got)
			}
		}
		// The other stream's result doesn't keep this one open
		chunks := proxy.seen(writeChunks)
		wantTimes(t, "chunks", chunks, 10*second, 20*second, 30*second)
		for _, c := range chunks {
			if message := c.message.(*pb.ChunkedScrapeResponse); !message.GetKeepalive() || message.GetChunkOneOf() != nil {
				t.Errorf("got %v", message)
			}
		}
	})
}

// A connection can go with nothing to say so while the heartbeats, over a newer one, are answered.
func TestAStreamThatGoesQuietEndsTheConnection(t *testing.T) {
	for _, quiet := range []string{readRequests, readPathNotices, "neither"} {
		t.Run(quiet, func(t *testing.T) {
			onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
				proxy.keepalive = 30_000
				a := start(t, network, nil)
				defer a.stop()
				for range 5 {
					elapse(29 * second)
					if quiet != readRequests {
						proxy.requests <- &pb.ScrapeRequest{Keepalive: true}
					}
					if quiet != readPathNotices {
						proxy.notices <- &pb.PathNotice{}
					}
				}
				if quiet == "neither" {
					wantTimes(t, "registrations", proxy.seen(registerAgent), 0)
					return
				}
				wantTimes(t, "registrations", proxy.seen(registerAgent), 0, 90*second)
				if want := quiet + ": the proxy sent nothing in 1m30s"; !strings.Contains(a.logged.String(), want) {
					t.Errorf("the log doesn't say %q: %s", want, a.logged)
				}
			})
		})
	}
}

// A proxy that asks for none would take one for a result, and sends none, so its streams can be quiet for ever.
func TestNoKeepalivesUnlessTheProxyAsks(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		defer a.stop()
		elapse(time.Hour)
		if len(proxy.seen(sendHeartBeat)) == 0 {
			t.Fatal("the agent isn't connected")
		}
		if got := len(proxy.seen(writeResponses)) + len(proxy.seen(writeChunks)); got != 0 {
			t.Errorf("got %d", got)
		}
		wantTimes(t, "registrations", proxy.seen(registerAgent), 0)
	})
}

// A Duration can't hold every number of milliseconds a proxy can send: the first two come out as less than a millisecond
// when they overflow, and the agent would send keepalives as fast as it can.
func TestAKeepaliveIntervalNoTimerCanHold(t *testing.T) {
	for _, millis := range []int64{18_446_744_073_710, -18_446_744_073_709, -1, math.MaxInt64, math.MinInt64} {
		t.Run(fmt.Sprint(millis), func(t *testing.T) {
			onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
				proxy.keepalive = millis
				a := start(t, network, nil)
				defer a.stop()
				elapse(10 * time.Millisecond)
				if got := len(proxy.seen(writeResponses)); got != 0 || !a.Connected() {
					t.Errorf("connected: %t, with %d keepalives in 10 milliseconds", a.Connected(), got)
				}
			})
		})
	}
}

func TestAHeartbeatGoesAfterFiveSecondsOfQuiet(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		// A stream's keepalives aren't word from the agent: the proxy evicts one that sends only those
		proxy.keepalive = 2_000
		a := start(t, network, nil)
		defer a.stop()
		elapse(12 * second)
		proxy.requests <- &pb.ScrapeRequest{ScrapeId: 1, Path: "metrics"}
		elapse(6 * second)
		wantTimes(t, "heartbeats", proxy.seen(sendHeartBeat), 5*second, 10*second, 17*second)
		if got := proxy.seen(sendHeartBeat)[0].message.(*pb.HeartBeatRequest).GetAgentId(); got != "7" {
			t.Errorf("got the heartbeat of %q", got)
		}
	})
}

func TestAnAgentTheProxyNoLongerKnowsConnectsAgain(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		defer a.stop()
		proxy.change(func() {
			proxy.heartBeat = func(context.Context) (*pb.HeartBeatResponse, error) {
				return &pb.HeartBeatResponse{Valid: false, Reason: "no such agent"}, nil
			}
		})
		elapse(6 * second)
		agents := proxy.seen(registerAgent)
		wantTimes(t, "registrations", agents, 0, 5*second)
		first, again := agents[0].message.(*pb.RegisterAgentRequest), agents[1].message.(*pb.RegisterAgentRequest)
		if first.GetLaunchId() != again.GetLaunchId() {
			t.Error("the agent isn't the same launch")
		}
		if len(proxy.seen(registerPath)) != 2 {
			t.Error("the path wasn't registered again")
		}
	})
}

// unanswered is what becomes of a heartbeat over a connection that is gone with nothing to say so.
func unanswered(ctx context.Context) (*pb.HeartBeatResponse, error) {
	<-ctx.Done()
	return nil, ctx.Err()
}

func TestHeartbeatsThatFail(t *testing.T) {
	refused := func(context.Context) (*pb.HeartBeatResponse, error) {
		return nil, status.Error(codes.Unavailable, "no")
	}
	for name, c := range map[string]struct {
		answer       func(context.Context) (*pb.HeartBeatResponse, error)
		failures     int
		reconnection []time.Duration
	}{
		"two in a row pass":           {refused, 2, nil},
		"three end the connection":    {refused, 3, []time.Duration{15 * second}},
		"two unanswered pass":         {unanswered, 2, nil},
		"three unanswered end it too": {unanswered, 3, []time.Duration{20 * second}},
	} {
		t.Run(name, func(t *testing.T) {
			onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
				var beats atomic.Int32
				proxy.heartBeat = func(ctx context.Context) (*pb.HeartBeatResponse, error) {
					// Two that fail, one that doesn't, and two more aren't three in a row
					if beat := int(beats.Add(1)); beat <= c.failures || (c.failures == 2 && (beat == 4 || beat == 5)) {
						return c.answer(ctx)
					}
					return &pb.HeartBeatResponse{Valid: true}, nil
				}
				a := start(t, network, nil)
				defer a.stop()
				elapse(45 * second)
				wantTimes(t, "registrations", proxy.seen(registerAgent), append([]time.Duration{0}, c.reconnection...)...)
			})
		})
	}
}

// A heartbeat waits behind a result that a slow link is still taking, and shows nothing by failing.
func TestAHeartbeatThatFailsWhileResultsGoOutDoesNotCount(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		proxy.heartBeat = unanswered
		a := start(t, network, nil)
		defer a.stop()
		// Each during a heartbeat
		for id := range int64(10) {
			elapse(7 * second)
			proxy.requests <- &pb.ScrapeRequest{ScrapeId: id + 1, Path: "metrics"}
		}
		// The last goes out during the heartbeat of 68 seconds, so the three after that are the ones in a row
		elapse(21 * second)
		wantTimes(t, "registrations", proxy.seen(registerAgent), 0, 90*second)
	})
}

func TestTheEndOfAnyStreamEndsTheConnection(t *testing.T) {
	for _, stream := range []string{readRequests, readPathNotices, writeResponses, writeChunks} {
		for how, err := range map[string]error{"done": nil, "failed": status.Error(codes.Unavailable, "going away")} {
			t.Run(stream+" "+how, func(t *testing.T) {
				onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
					a := start(t, network, nil)
					defer a.stop()
					elapse(4 * second)
					proxy.end(stream, err)
					wantTimes(t, "registrations", proxy.seen(registerAgent), 0, 4*second)
					if network.dialed() != 2 {
						t.Errorf("dialed %d times, want a connection for each attempt", network.dialed())
					}
				})
			})
		}
	}
}

// A proxy that stops reading leaves the agent waiting to send, where it has to see the stream's end, and its own.
func TestASendThatWaits(t *testing.T) {
	waiting := func(t *testing.T, network *fakeNet, proxy *fakeProxy) *running {
		proxy.stalled = true
		large := randomBytes(1_000_000)
		a := start(t, network, func(c *Config) {
			c.Paths[0].Handler = http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write(large) })
		})
		// The first's result waits for the proxy to read, and the second's for the first's
		proxy.requests <- &pb.ScrapeRequest{ScrapeId: 1, Path: "metrics"}
		proxy.requests <- &pb.ScrapeRequest{ScrapeId: 2, Path: "metrics"}
		elapse(4 * second)
		return a
	}
	t.Run("ends with the stream", func(t *testing.T) {
		onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
			a := waiting(t, network, proxy)
			defer a.stop()
			proxy.end(writeChunks, status.Error(codes.Unavailable, "going away"))
			wantTimes(t, "registrations", proxy.seen(registerAgent), 0, 4*second)
			if !strings.Contains(a.logged.String(), "going away") {
				t.Errorf("the log doesn't say why: %s", a.logged)
			}
		})
	})
	t.Run("ends with the agent", func(t *testing.T) {
		onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) { waiting(t, network, proxy).stop() })
	})
}

// Every attempt is a new connection: a gRPC channel that is kept backs off by itself, for up to 2 minutes.
func TestTheAgentTriesEveryThreeSecondsForAsLongAsItTakes(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		network := newFakeNet()
		a := start(t, network, nil)
		elapse(time.Hour)
		if got, want := network.dialed(), 60*60/3+1; got != want {
			t.Errorf("dialed %d times in an hour, want %d", got, want)
		}
		startFakeProxy(t, network, firstProxy)
		defer a.stop()
		elapse(3 * second)
		if !a.Connected() {
			t.Error("the agent didn't find the proxy that came")
		}
	})
}

func TestAConnectionThatDropsAtOnceIsStillPaced(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		defer a.stop()
		for range 3 {
			proxy.end(readRequests, nil)
			elapse(3 * second)
		}
		wantTimes(t, "registrations", proxy.seen(registerAgent), 0, 3*second, 6*second, 9*second)
	})
}

func TestFailover(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		network := newFakeNet()
		// The first is down, and the second refuses the agent
		backup, third := startFakeProxy(t, network, secondProxy), startFakeProxy(t, network, thirdProxy)
		backup.refusal = "not welcome"
		a := start(t, network, func(c *Config) { c.Proxies = []string{firstProxy, secondProxy, thirdProxy} })
		defer a.stop()

		if a.Connected() || a.ProxyEndpoint() != secondProxy {
			t.Errorf("after the first failed: connected %t, next %s", a.Connected(), a.ProxyEndpoint())
		}
		elapse(6 * second)
		if !a.Connected() || a.ProxyEndpoint() != thirdProxy {
			t.Fatalf("connected %t, to %s", a.Connected(), a.ProxyEndpoint())
		}
		agent := third.seen(registerAgent)[0].message.(*pb.RegisterAgentRequest)
		if agent.GetCurrentEndpointIndex() != 2 || agent.GetAgentId() != "7" {
			t.Errorf("got %v", agent)
		}
	})
}

// The proxies are an order of preference, so an agent that loses one starts again from the first, not from the next.
func TestADroppedConnectionGoesBackToTheFirstProxy(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		network := newFakeNet()
		backup, third := startFakeProxy(t, network, secondProxy), startFakeProxy(t, network, thirdProxy)
		a := start(t, network, func(c *Config) { c.Proxies = []string{firstProxy, secondProxy, thirdProxy} })
		defer a.stop()
		elapse(3 * second)

		first := startFakeProxy(t, network, firstProxy)
		elapse(time.Minute)
		if len(first.seen(connectAgent)) != 0 || a.ProxyEndpoint() != secondProxy {
			t.Errorf("connected to %s, want the second, for as long as it works", a.ProxyEndpoint())
		}
		backup.end(readRequests, nil)
		if len(first.seen(registerAgent)) != 1 || len(third.seen(connectAgent)) != 0 || a.ProxyEndpoint() != firstProxy {
			t.Errorf("then connected to %s, want the first", a.ProxyEndpoint())
		}
	})
}

// retryable are the causes docs/AGENT_PROTOCOL.md says to retry, to which AgentProtocolDocTest holds isRetryable.
var retryable = []pb.PathRejectionCause{
	pb.PathRejectionCause_HELD_BY_ANOTHER_IDENTITY, pb.PathRejectionCause_CONSOLIDATION_MISMATCH,
	pb.PathRejectionCause_HELD_BY_ANOTHER_AGENT, pb.PathRejectionCause_PATH_FULL, pb.PathRejectionCause_PATH_BUDGET_FULL,
}

// retryTimes is when a path the agent doesn't have is asked for in 800 seconds: after 10 twice, then double, up to 5
// minutes.
var retryTimes = []time.Duration{
	10 * second, 20 * second, 40 * second, 80 * second, 160 * second, 320 * second, 620 * second,
}

func TestARefusedPathIsRetriedOnlyForACauseThatCanClear(t *testing.T) {
	const unknown = 99
	causes := []pb.PathRejectionCause{unknown}
	for number := range pb.PathRejectionCause_name {
		// The proxy accepts a path with the first, and the other is no word on the path
		if cause := pb.PathRejectionCause(number); cause != accepted && cause != pb.PathRejectionCause_INVALID_AGENT {
			causes = append(causes, cause)
		}
	}
	for _, cause := range causes {
		t.Run(cause.String(), func(t *testing.T) {
			onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
				proxy.pathCause = func(path string) pb.PathRejectionCause {
					if path == "refused" {
						return cause
					}
					return accepted
				}
				a := start(t, network, func(c *Config) {
					c.Paths = append(c.Paths, Path{Path: "refused", Handler: http.HandlerFunc(noMetrics)})
				})
				defer a.stop()
				elapse(800 * second)
				want := []time.Duration{0, 0}
				if slices.Contains(retryable, cause) {
					want = append(want, retryTimes...)
				}
				wantTimes(t, "registrations", proxy.seen(registerPath), want...)
				if len(proxy.seen(registerAgent)) != 1 {
					t.Error("the connection ended, though the agent serves another path")
				}
			})
		})
	}
}

// A call that fails says nothing of the path. It ends an attempt to connect, but not a connection that works.
func TestARetryThatFailsIsTriedAgain(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		proxy.answerPaths(pb.PathRejectionCause_PATH_FULL)
		a := start(t, network, nil)
		defer a.stop()
		proxy.failPaths(status.Error(codes.Internal, "no"))
		elapse(15 * second)
		proxy.failPaths(nil)
		proxy.answerPaths(accepted)
		elapse(time.Hour)
		wantTimes(t, "agents", proxy.seen(registerAgent), 0)
		wantTimes(t, "paths", proxy.seen(registerPath), 0, 10*second, 20*second)
	})
}

func TestACallTheProxyNeverAnswersEndsTheAttempt(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		answer := make(chan struct{})
		defer close(answer)
		proxy.pathError = func(string) error { <-answer; return nil }
		a := start(t, network, nil)
		defer a.stop()
		elapse(35 * second)
		wantTimes(t, "registrations", proxy.seen(registerAgent), 0, 30*second)
	})
}

func TestARegistrationThatFailsEndsTheAttempt(t *testing.T) {
	for name, fail := range map[string]func(*fakeProxy){
		"with an error": func(p *fakeProxy) {
			p.pathError = func(path string) error {
				if path == "metrics" {
					return nil
				}
				return status.Error(codes.Internal, "no")
			}
		},
		"as the proxy no longer knows the agent": func(p *fakeProxy) {
			p.pathCause = func(path string) pb.PathRejectionCause {
				if path == "metrics" {
					return accepted
				}
				return pb.PathRejectionCause_INVALID_AGENT
			}
		},
	} {
		t.Run(name, func(t *testing.T) {
			onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
				fail(proxy)
				a := start(t, network, func(c *Config) {
					c.Paths = append(c.Paths, Path{Path: "other", Handler: http.HandlerFunc(noMetrics)})
				})
				defer a.stop()
				if a.Connected() {
					t.Error("connected without one of its paths, which the proxy didn't refuse")
				}
				proxy.failPaths(nil)
				proxy.answerPaths(accepted)
				elapse(3 * second)
				if !a.Connected() {
					t.Error("didn't try again")
				}
			})
		})
	}
}

func TestEachRefusedPathIsRetriedAsItFallsDue(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		proxy.answerPaths(pb.PathRejectionCause_PATH_FULL)
		a := start(t, network, func(c *Config) {
			c.Paths = append(c.Paths, Path{Path: "other", Handler: http.HandlerFunc(noMetrics)})
		})
		defer a.stop()
		elapse(45 * second)
		at := map[string][]call{}
		for _, c := range proxy.seen(registerPath) {
			path := c.message.(*pb.RegisterPathRequest).GetPath()
			at[path] = append(at[path], c)
		}
		for _, path := range []string{"metrics", "other"} {
			wantTimes(t, path, at[path], 0, 10*second, 20*second, 40*second)
		}
	})
}

func TestAnAgentLeftWithNothingToServeTriesItsNextProxy(t *testing.T) {
	for name, causes := range map[string][]pb.PathRejectionCause{
		"at once":       {pb.PathRejectionCause_NOT_AUTHORIZED},
		"after a retry": {pb.PathRejectionCause_PATH_FULL, pb.PathRejectionCause_NOT_AUTHORIZED},
	} {
		t.Run(name, func(t *testing.T) {
			onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
				startFakeProxy(t, network, secondProxy)
				proxy.pathCause = func(string) pb.PathRejectionCause {
					cause := causes[0]
					if len(causes) > 1 {
						causes = causes[1:]
					}
					return cause
				}
				a := start(t, network, func(c *Config) { c.Proxies = []string{firstProxy, secondProxy} })
				defer a.stop()
				// The retry is at 10 seconds, and a second attempt at the first proxy would put off the next one's
				elapse(10 * second)
				if !a.Connected() || a.ProxyEndpoint() != secondProxy {
					t.Errorf("connected %t, to %s", a.Connected(), a.ProxyEndpoint())
				}
				said := strings.Contains(a.logged.String(), "The agent is connected\" proxy="+firstProxy)
				if said != (len(proxy.seen(readRequests)) == 1) || said != (name == "after a retry") {
					t.Errorf("the log says the agent connected to a proxy that refused every path: %t", said)
				}
			})
		})
	}
}

func TestStoppingIsPrompt(t *testing.T) {
	t.Run("between attempts", func(t *testing.T) {
		synctest.Test(t, func(t *testing.T) {
			a := start(t, newFakeNet(), nil)
			elapse(second)
			a.stop()
			if !strings.Contains(a.logged.String(), "The agent stopped") {
				t.Errorf("the log doesn't say it stopped: %s", a.logged)
			}
		})
	})
	t.Run("while it dials", func(t *testing.T) {
		synctest.Test(t, func(t *testing.T) {
			config := Config{Proxies: []string{firstProxy}, Paths: validConfig().Paths}
			a := newAgent(t, config, grpc.WithContextDialer(func(ctx context.Context, _ string) (net.Conn, error) {
				<-ctx.Done() // No answer, as from an address nothing is at
				return nil, ctx.Err()
			}))
			ctx, cancel := context.WithCancel(t.Context())
			time.AfterFunc(second, cancel)
			started := time.Now()
			if err := a.Run(ctx); err != nil || time.Since(started) != second {
				t.Errorf("got %v after %v", err, time.Since(started))
			}
		})
	})
	t.Run("with a handler that won't return", func(t *testing.T) {
		onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
			a := start(t, network, func(c *Config) {
				c.Paths[0].Handler = http.HandlerFunc(func(http.ResponseWriter, *http.Request) { time.Sleep(time.Minute) })
			})
			proxy.requests <- &pb.ScrapeRequest{ScrapeId: 1, Path: "metrics"}
			synctest.Wait()
			a.stop()
			time.Sleep(time.Minute) // Lets the handler end, which the bubble waits for
		})
	})
}

// stuckConn is a connection that takes nothing more once it's stuck, as one whose link has gone doesn't once its buffers
// are full, until it's closed.
type stuckConn struct {
	net.Conn
	stuck  *atomic.Bool
	closed context.Context
	close  context.CancelFunc
}

func (c *stuckConn) Write(data []byte) (int, error) {
	if c.stuck.Load() {
		<-c.closed.Done()
		return 0, net.ErrClosed
	}
	return c.Conn.Write(data)
}

func (c *stuckConn) Close() error {
	c.close()
	return c.Conn.Close()
}

// gRPC gives such a connection 5 seconds to take its last message.
func TestStoppingDoesNotWaitForAConnectionThatTakesNothing(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		var stuck atomic.Bool
		a := newAgent(t, Config{Proxies: []string{firstProxy}, Paths: validConfig().Paths}, grpc.WithContextDialer(
			func(ctx context.Context, address string) (net.Conn, error) {
				conn, err := network.dial(ctx, address)
				closed, closeIt := context.WithCancel(context.Background())
				return &stuckConn{Conn: conn, stuck: &stuck, closed: closed, close: closeIt}, err
			}))
		ctx, stop := context.WithCancel(t.Context())
		ended := make(chan error, 1)
		go func() { ended <- a.Run(ctx) }()
		elapse(second)
		if !a.Connected() {
			t.Fatal("the agent isn't connected")
		}
		stuck.Store(true)
		stopped := time.Now()
		stop()
		if err := <-ended; err != nil {
			t.Errorf("Run returned %v", err)
		}
		if took := time.Since(stopped); took != closeTime {
			t.Errorf("Run took %v to return, want %v", took, closeTime)
		}
		elapse(10 * second) // Lets gRPC finish, which the bubble waits for
	})
}

func TestAnAgentRunsOnceAtATime(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		if err := a.Run(t.Context()); err == nil {
			t.Error("a second Run started beside the first")
		}
		a.stop()
		ctx, cancel := context.WithTimeout(t.Context(), second)
		defer cancel()
		if err := a.Run(ctx); err != nil {
			t.Errorf("a Run after the first ended: %v", err)
		}
		if len(proxy.seen(registerAgent)) != 2 {
			t.Error("it didn't connect")
		}
	})
}

// An agent tries every 3 seconds, so a proxy that's down for a day would fill the log with one line.
func TestAFailureThatRepeatsIsAWarningOnceInTenMinutes(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		proxy.refusal = "not welcome"
		a := start(t, network, func(c *Config) { c.Proxies = []string{firstProxy, secondProxy, thirdProxy} })
		elapse(25 * time.Minute)
		a.stop()
		// The other two are down
		for text, want := range map[string]int{"not welcome": 3, "connection refused": 6} {
			if got := strings.Count(a.logged.String(), text); got != want {
				t.Errorf("%q is in the log %d times, want %d", text, got, want)
			}
		}
	})
}

// An agent whose token doesn't allow its only path connects every 3 seconds, and is refused each time.
func TestAPathRefusedOnEveryConnectionIsAWarningOnceInTenMinutes(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		proxy.pathCause = func(path string) pb.PathRejectionCause {
			if path == "metrics" {
				return pb.PathRejectionCause_NOT_AUTHORIZED
			}
			return pb.PathRejectionCause_INVALID_PATH
		}
		a := start(t, network, func(c *Config) { c.Paths = append(c.Paths, Path{Path: "other", Handler: c.Paths[0].Handler}) })
		elapse(25 * time.Minute)
		a.stop()
		for _, cause := range []string{"NOT_AUTHORIZED", "INVALID_PATH"} {
			if got := strings.Count(a.logged.String(), "cause="+cause); got != 3 {
				t.Errorf("the log has %s %d times, want 3", cause, got)
			}
		}
	})
}

func TestAnotherFailureIsAWarningAtOnce(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		proxy.refusal = "not welcome"
		proxy.answerPaths(pb.PathRejectionCause_NOT_AUTHORIZED)
		a := start(t, network, nil)
		elapse(second)
		proxy.change(func() { proxy.refusal = "" })
		elapse(3 * second)
		proxy.answerPaths(pb.PathRejectionCause_INVALID_PATH)
		elapse(3 * second)
		a.stop()
		for _, want := range []string{"not welcome", errNothingToServe.Error(), "NOT_AUTHORIZED", "INVALID_PATH"} {
			if !strings.Contains(a.logged.String(), want) {
				t.Errorf("%q isn't in the log: %s", want, a.logged)
			}
		}
	})
}

// gRPC gives nearly every failure to connect the same code, so the code alone doesn't tell one from the next.
func TestAnotherCauseOfTheSameCodeIsAWarningAtOnce(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		network := newFakeNet()
		a := start(t, network, nil)
		elapse(time.Minute)
		const untrusted = "tls: failed to verify certificate: x509: certificate signed by unknown authority"
		network.fail(func() error { return errors.New(untrusted) })
		elapse(time.Minute)
		// Back to the first, as with a name that has two addresses
		network.fail(func() error { return errors.New("connection refused") })
		elapse(time.Minute)
		a.stop()
		for _, cause := range []string{"connection refused", untrusted} {
			if got := strings.Count(a.logged.String(), cause); got != 1 {
				t.Errorf("%q is in the log %d times, want 1: %s", cause, got, a.logged)
			}
		}
	})
}

func TestAFailureWhoseTextDiffersEachTimeIsStillOneWarning(t *testing.T) {
	for name, failure := range map[string]func() error{
		"a local port": func() error {
			port := 50000 + time.Now().Second()
			return fmt.Errorf("read tcp 10.0.0.9:%d->%s: read: connection reset by peer", port, firstProxy)
		},
		"the time": func() error {
			return errors.New("x509: certificate has expired or is not yet valid: current time " +
				time.Now().Format(time.RFC3339) + " is after 1999-01-01T00:00:00Z")
		},
	} {
		t.Run(name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				network := newFakeNet()
				network.fail(failure)
				a := start(t, network, nil)
				elapse(9 * time.Minute)
				a.stop()
				if got := strings.Count(a.logged.String(), "level=WARN"); got != 1 {
					t.Errorf("got %d warnings, want 1: %s", got, a.logged)
				}
			})
		})
	}
}

// As a gateway's can, with the request's ID in it
func TestAFailureThatIsAlwaysNewCannotFloodTheLog(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		network := newFakeNet()
		network.fail(func() error { return errors.New("no upstream for request " + rand.Text()) })
		a := start(t, network, nil)
		elapse(25 * time.Minute)
		a.stop()
		if got := strings.Count(a.logged.String(), "level=WARN"); got != 15 {
			t.Errorf("got %d warnings in 25 minutes, want 5 in each 10", got)
		}
	})
}

// gRPC puts so many words before the cause that a name as long as a load balancer's was cut off.
func TestTheLogNamesTheHostACertificateIsNotFor(t *testing.T) {
	server := httptest.NewTLSServer(nil)
	defer server.Close()
	const host = "k8s-monitoring-prometheusproxy-0a1b2c3d4e-5f6a7b8c9d0e1f2a.elb.us-west-2.amazonaws.com"
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, func(c *Config) {
			trusted := x509.NewCertPool()
			trusted.AddCert(server.Certificate())
			c.TLS = &tls.Config{RootCAs: trusted, ServerName: host}
		})
		a.stop()
		if want := ", not " + host; !strings.Contains(a.logged.String(), want) {
			t.Errorf("%q isn't in the log: %s", want, a.logged)
		}
	}, grpc.Creds(credentials.NewServerTLSFromCert(&server.TLS.Certificates[0])))
}

// The docs name these two of gRPC's errors, which don't say what is wrong, so they have to stay as they are.
func TestTheErrorsTheDocsExplainAreGRPCs(t *testing.T) {
	t.Setenv("HTTPS_PROXY", "")
	t.Setenv("https_proxy", "")
	for name, c := range map[string]struct {
		proxy func(t *testing.T) string
		want  string
	}{
		"a name DNS doesn't know": {func(t *testing.T) string {
			fakeDNS(t, nil)
			return "proxy.example.com:50051"
		}, "produced zero addresses: the proxy's host name wasn't found"},
		"a proxy that expects TLS": {startTLSProxy, "error reading server preface"},
	} {
		t.Run(name, func(t *testing.T) {
			var logged bytes.Buffer
			config := validConfig()
			config.Proxies = []string{c.proxy(t)}
			config.Logger = slog.New(slog.NewTextHandler(&logged, nil))
			a := newAgent(t, config)
			a.warned = map[warning]map[string]time.Time{}
			ctx, cancel := context.WithTimeout(t.Context(), 10*second)
			defer cancel()
			_, err := a.connect(ctx)
			if err == nil {
				t.Fatal("it connected")
			}
			a.warnOfFailure(err)
			if !strings.Contains(logged.String(), c.want) {
				t.Errorf("the log doesn't say %q: %s", c.want, logged.String())
			}
		})
	}
}

// startTLSProxy returns the address of a proxy that expects TLS. It listens on a real port, since on the in-memory
// network an agent without TLS can fail to send before it reads that the proxy hung up, which is another error.
func startTLSProxy(t *testing.T) string {
	t.Helper()
	certified := httptest.NewTLSServer(nil) // For its certificate
	certified.Close()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	server := grpc.NewServer(grpc.Creds(credentials.NewServerTLSFromCert(&certified.TLS.Certificates[0])))
	go func() { _ = server.Serve(listener) }()
	t.Cleanup(server.Stop)
	return listener.Addr().String()
}

// gRPC has one codec for the whole program, and one such as vtprotobuf's takes only messages generated with its helpers.
func TestAnAgentConnectsWhateverCodecTheProgramHas(t *testing.T) {
	original := encoding.GetCodecV2(proto.Name)
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		encoding.RegisterCodecV2(refusingCodec{})
		defer encoding.RegisterCodecV2(original)
		large := randomBytes(chunkSize * 2)
		a := start(t, network, func(c *Config) {
			c.Paths = append(c.Paths, Path{Path: "large", Handler: http.HandlerFunc(
				func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write(large) },
			)})
		})
		defer a.stop()
		if !a.Connected() {
			t.Fatalf("the agent isn't connected: %s", a.logged)
		}
		proxy.requests <- &pb.ScrapeRequest{ScrapeId: 1, Path: "metrics"}
		proxy.requests <- &pb.ScrapeRequest{ScrapeId: 2, Path: "large"}
		if got := proxy.seen(writeResponses); len(got) != 1 {
			t.Errorf("got the answers %v", got)
		}
		var zipped []byte
		for _, part := range proxy.seen(writeChunks) {
			zipped = append(zipped, part.message.(*pb.ChunkedScrapeResponse).GetChunk().GetChunkBytes()...)
		}
		if !bytes.Equal(unzipped(t, zipped), large) {
			t.Error("a large result didn't come as it was")
		}
		// A gateway's rule may not expect a codec's name after it
		for _, name := range []string{connectAgent, registerAgent, readRequests, writeChunks} {
			for _, c := range proxy.seen(name) {
				if got := c.metadata.Get("content-type"); !slices.Equal(got, []string{"application/grpc"}) {
					t.Errorf("%s has the content type %q", name, got)
				}
			}
		}
	}, grpc.ForceServerCodecV2(original))
}

type refusingCodec struct{}

func (refusingCodec) Name() string { return proto.Name }

func (refusingCodec) Marshal(message any) (mem.BufferSlice, error) {
	return nil, fmt.Errorf("failed to marshal, message is %T (missing helpers)", message)
}

func (refusingCodec) Unmarshal(_ mem.BufferSlice, message any) error {
	return fmt.Errorf("failed to unmarshal, message is %T (missing helpers)", message)
}

func TestAnEndpointWithAZoneIsDialed(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		const address = "[fe80::1%eth0]:50051"
		network := newFakeNet()
		startFakeProxy(t, network, address)
		a := start(t, network, func(c *Config) { c.Proxies = []string{address} })
		defer a.stop()
		if !a.Connected() {
			t.Errorf("the agent isn't connected: %s", a.logged)
		}
	})
}

func TestTheProxysWordsCannotFloodTheLog(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		proxy.refusal = "first\nlevel=INFO msg=forged" + strings.Repeat("x", 1_000_000)
		a := start(t, network, nil)
		a.stop()
		if !strings.Contains(a.logged.String(), "forged") {
			t.Fatalf("the log doesn't say why: %s", a.logged)
		}
		if a.logged.Len() > 2000 || strings.Contains(a.logged.String(), "\nlevel=INFO msg=forged") {
			t.Errorf("got %d bytes of log: %.300s", a.logged.Len(), a.logged)
		}
	})
}

func TestTheProxysWordsCannotFloodTheLogOnARetryEither(t *testing.T) {
	onNetwork(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		proxy.answerPaths(pb.PathRejectionCause_PATH_FULL)
		var logged bytes.Buffer
		a := start(t, network, func(c *Config) {
			c.Logger = slog.New(slog.NewTextHandler(&logged, &slog.HandlerOptions{Level: slog.LevelDebug}))
		})
		proxy.failPaths(status.Error(codes.Internal, strings.Repeat("x", 100_000)))
		elapse(15 * second)
		a.stop()
		if !strings.Contains(logged.String(), "xxx") || logged.Len() > 5000 {
			t.Errorf("got %d bytes of log: %.300s", logged.Len(), logged.String())
		}
	})
}
