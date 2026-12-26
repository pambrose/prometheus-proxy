package agent

import (
	"context"
	"net"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/keepalive"

	"github.com/pambrose/prometheus-proxy/go/internal/pb"
)

// How long a retiring proxy's connection takes calls, give or take a tenth of it, which gRPC varies it by.
const connectionAge = 100 * second

// retiring runs a test against a proxy whose connections each take no more calls once they reach connectionAge, though
// the streams open on them go on.
func retiring(t *testing.T, test func(t *testing.T, network *fakeNet, proxy *fakeProxy)) {
	t.Helper()
	onNetwork(t, test, grpc.KeepaliveParams(keepalive.ServerParameters{MaxConnectionAge: connectionAge}))
}

// wantOwnConnections fails a test whose agent made a call on a connection it hadn't got its ID on, which a proxy with
// its transport filter on refuses, and counts as an agent that names another.
func (p *fakeProxy) wantOwnConnections(t *testing.T) {
	t.Helper()
	synctest.Wait()
	p.mu.Lock()
	defer p.mu.Unlock()
	connected := map[int]bool{}
	for _, c := range p.calls {
		if c.name == connectAgent {
			connected[c.conn] = true
		} else if !connected[c.conn] {
			t.Fatalf("%s at %v named the agent on connection %d, which didn't give it its ID", c.name, c.at, c.conn)
		}
	}
}

func TestAnIdleAgentConnectsAgainWhenItsConnectionTakesNoMoreCalls(t *testing.T) {
	retiring(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		defer a.stop()
		elapse(10 * connectionAge)

		proxy.wantOwnConnections(t)
		// Each connection lasts its age, and up to the next heartbeat
		if got := len(proxy.seen(registerAgent)); got < 9 || got > 12 {
			t.Errorf("registered %d times in 10 connections' ages", got)
		}
		if !a.Connected() {
			t.Error("the agent isn't connected")
		}
		if log := a.logged.String(); !strings.Contains(log, errRetired.Error()) {
			t.Errorf("the log doesn't say why: %s", log)
		}
	})
}

// An agent that answers scrapes has no heartbeat due, so its next call can be about a path.
func TestABusyAgentConnectsAgainForItsNextCall(t *testing.T) {
	retiring(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		a := start(t, network, nil)
		defer a.stop()
		scrapes := 0
		scrapeUntil := func(done time.Duration) {
			for time.Since(network.started) < done {
				scrapes++
				proxy.requests <- &pb.ScrapeRequest{ScrapeId: int64(scrapes), Path: "metrics"}
				elapse(4 * second)
			}
		}
		scrapeUntil(connectionAge * 3 / 2)
		if got := len(proxy.seen(writeResponses)); got != scrapes {
			t.Errorf("answered %d of %d scrapes: the open streams go on", got, scrapes)
		}
		wantTimes(t, "registrations", proxy.seen(registerAgent), 0)
		wantTimes(t, "heartbeats", proxy.seen(sendHeartBeat))

		freed := time.Since(network.started)
		proxy.notices <- free()
		elapse(0)
		wantTimes(t, "registrations", proxy.seen(registerAgent), 0, freed)
		proxy.wantOwnConnections(t)
		if !a.Connected() {
			t.Error("the agent isn't connected")
		}
	})
}

// The call for a later path needs another connection, and is cut short: the log gives the reason, not that.
func TestAConnectionRetiredAsTheAgentRegistersSaysSo(t *testing.T) {
	retiring(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		const answer = connectionAge / 5
		proxy.pathError = func(string) error {
			time.Sleep(answer)
			return nil
		}
		// Asked for in 7 rounds, the last of them past the connection's age
		a := start(t, network, withPaths(7*maxAskedAtOnce))
		elapse(connectionAge * 3 / 2)

		if len(proxy.seen(readRequests)) != 0 {
			t.Error("the agent had registered before its connection was retired")
		}
		proxy.wantOwnConnections(t)
		if log := a.logged.String(); !strings.Contains(log, errRetired.Error()) {
			t.Errorf("the log doesn't say why: %s", log)
		}
		a.stop()
		elapse(answer) // For the proxy to be done with the call it was answering
	})
}

// With its filter off, as behind nginx, which retires a connection after an hour, a proxy knows an agent by the ID in
// its calls, whichever connection they come on.
func TestAnAgentGoesOnOverAnotherConnectionWithTheTransportFilterOff(t *testing.T) {
	retiring(t, func(t *testing.T, network *fakeNet, proxy *fakeProxy) {
		proxy.filterOff = true
		a := start(t, network, nil)
		defer a.stop()
		elapse(10 * connectionAge)

		wantTimes(t, "registrations", proxy.seen(registerAgent), 0)
		if got := network.dialed(); got < 9 {
			t.Errorf("dialed %d times in 10 connections' ages", got)
		}
		if got := len(proxy.seen(sendHeartBeat)); got < 190 {
			t.Errorf("sent %d heartbeats in 1000 seconds", got)
		}
		if log := a.logged.String(); strings.Contains(log, "WARN") {
			t.Errorf("logged a warning: %s", log)
		}
	})
}

// A name with two addresses can be dialed at both, and the one that loses can still be at its handshake, called off,
// once the other has given the agent its ID.
func TestADialThatWasCalledOffDoesNotRetireTheConnection(t *testing.T) {
	attempt, end := context.WithCancelCause(t.Context())
	defer end(nil)
	b := &binding{TransportCredentials: insecure.NewCredentials(), retire: end}
	client, server := net.Pipe()
	defer func() { _, _ = client.Close(), server.Close() }()
	if _, _, err := b.ClientHandshake(t.Context(), "", client); err != nil {
		t.Fatalf("refused before the agent had an ID: %v", err)
	}
	b.bind()

	calledOff, cancel := context.WithCancel(t.Context())
	cancel()
	if _, _, err := b.ClientHandshake(calledOff, "", client); err == nil {
		t.Error("took a dial that was called off")
	}
	if attempt.Err() != nil {
		t.Error("a dial that was called off retired the connection")
	}

	for range 2 { // gRPC tries each of a name's addresses
		if _, _, err := b.ClientHandshake(t.Context(), "", client); err != errRetired {
			t.Errorf("got %v, want %v", err, errRetired)
		}
	}
	if cause := context.Cause(attempt); cause != errRetired {
		t.Errorf("the attempt ended with %v, want %v", cause, errRetired)
	}
}
