package agent

import (
	"context"
	"errors"
	"net"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/stats"
	"google.golang.org/grpc/status"
	"google.golang.org/grpc/test/bufconn"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/emptypb"

	"github.com/pambrose/prometheus-proxy/go/internal/pb"
)

// The names of the calls an agent makes.
const (
	connectAgent       = "connectAgent"
	connectAgentNoFilt = "connectAgentWithTransportFilterDisabled"
	registerAgent      = "registerAgent"
	registerPath       = "registerPath"
	sendHeartBeat      = "sendHeartBeat"
	readRequests       = "readRequestsFromProxy"
	readPathNotices    = "readPathNoticesFromProxy"
	writeResponses     = "writeResponsesToProxy"
	writeChunks        = "writeChunkedResponsesToProxy"
)

// accepted is the cause of a path the proxy doesn't refuse.
const accepted = pb.PathRejectionCause_REJECTION_CAUSE_UNSPECIFIED

// A network in memory, on which only the proxies a test starts are listening. Nothing in it waits on anything but the
// test's goroutines, so in a synctest bubble its time is the bubble's: the agent keeps its real timings, and a test can
// say to the instant when something happens.
type fakeNet struct {
	mu        sync.Mutex
	started   time.Time
	listeners map[string]*bufconn.Listener
	dials     int
	failure   func() error // How dialing an address fails when nothing listens there
}

func newFakeNet() *fakeNet {
	return &fakeNet{
		started:   time.Now(),
		listeners: map[string]*bufconn.Listener{},
		failure:   func() error { return errors.New("connection refused") },
	}
}

func (n *fakeNet) dial(ctx context.Context, address string) (net.Conn, error) {
	n.mu.Lock()
	n.dials++
	listener, failure := n.listeners[address], n.failure
	n.mu.Unlock()
	if listener == nil {
		return nil, failure()
	}
	return listener.DialContext(ctx)
}

// fail changes how dialing an address fails when nothing listens there.
func (n *fakeNet) fail(failure func() error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.failure = failure
}

// dialed returns how many times an agent has dialed.
func (n *fakeNet) dialed() int {
	synctest.Wait()
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.dials
}

// elapse lets d pass, and then everything due by the end of it happen.
func elapse(d time.Duration) {
	time.Sleep(d)
	synctest.Wait()
}

// call is a call an agent made, and when.
type call struct {
	name     string
	at       time.Duration
	message  proto.Message
	metadata metadata.MD
	conn     int // Which of the proxy's connections it came on, from 1
}

// fakeProxy is a proxy that keeps what an agent sends it, and fails as a test asks, which a real one can't be made to.
// It holds an agent only to what the test looks for: the conformance suite runs the agent against the real one.
type fakeProxy struct {
	net    *fakeNet
	server *grpc.Server

	// How it answers; a test sets them before the agent runs, or with change.
	agentID      string
	filterOff    bool                                                     // Whether its transport filter is off
	connectError error                                                    // How the call to connect fails, when it does
	refusal      string                                                   // Why it refuses an agent, when it does
	keepalive    int64                                                    // How often it asks for keepalives, in milliseconds
	pathError    func(path string) error                                  // How a path's registration fails, when it does
	stalled      bool                                                     // Whether it leaves what the agent streams to it unread
	unknown      string                                                   // A stream to the agent it's too old to have
	pathCause    func(path string) pb.PathRejectionCause                  // Why it refuses a path, unspecified when it doesn't
	heartBeat    func(ctx context.Context) (*pb.HeartBeatResponse, error) // Its answer to a heartbeat

	mu       sync.Mutex
	calls    []call
	conns    int
	requests chan *pb.ScrapeRequest
	notices  chan *pb.PathNotice
	ends     map[string]chan error
}

func startFakeProxy(t *testing.T, network *fakeNet, address string, options ...grpc.ServerOption) *fakeProxy {
	t.Helper()
	p := &fakeProxy{
		net:       network,
		agentID:   "7",
		pathCause: func(string) pb.PathRejectionCause { return accepted },
		pathError: func(string) error { return nil },
		heartBeat: func(context.Context) (*pb.HeartBeatResponse, error) {
			return &pb.HeartBeatResponse{Valid: true}, nil
		},
		requests: make(chan *pb.ScrapeRequest, 100),
		notices:  make(chan *pb.PathNotice, 100),
		ends:     map[string]chan error{},
	}
	p.server = grpc.NewServer(append(options, grpc.StatsHandler(connCounter{p}))...)
	p.server.RegisterService(&fakeService, p)
	listener := bufconn.Listen(1024 * 1024)
	network.mu.Lock()
	network.listeners[address] = listener
	network.mu.Unlock()
	go func() { _ = p.server.Serve(listener) }()
	t.Cleanup(p.server.Stop)
	return p
}

// connCounter numbers a proxy's connections, for its calls to say which they came on.
type connCounter struct{ proxy *fakeProxy }

type connKey struct{}

func (c connCounter) TagConn(ctx context.Context, _ *stats.ConnTagInfo) context.Context {
	c.proxy.mu.Lock()
	defer c.proxy.mu.Unlock()
	c.proxy.conns++
	return context.WithValue(ctx, connKey{}, c.proxy.conns)
}

func (connCounter) HandleConn(context.Context, stats.ConnStats)                     {}
func (connCounter) TagRPC(ctx context.Context, _ *stats.RPCTagInfo) context.Context { return ctx }
func (connCounter) HandleRPC(context.Context, stats.RPCStats)                       {}

func (p *fakeProxy) change(change func()) {
	p.mu.Lock()
	defer p.mu.Unlock()
	change()
}

// answerPaths has the proxy answer each registration from now on with cause, as one that accepts them or refuses them.
func (p *fakeProxy) answerPaths(cause pb.PathRejectionCause) {
	p.change(func() { p.pathCause = func(string) pb.PathRejectionCause { return cause } })
}

// failPaths has each registration from now on fail with err, or be answered when it's nil.
func (p *fakeProxy) failPaths(err error) {
	p.change(func() { p.pathError = func(string) error { return err } })
}

func (p *fakeProxy) keep(ctx context.Context, name string, message proto.Message) {
	incoming, _ := metadata.FromIncomingContext(ctx)
	conn, _ := ctx.Value(connKey{}).(int)
	p.mu.Lock()
	defer p.mu.Unlock()
	p.calls = append(p.calls, call{
		name: name, at: time.Since(p.net.started), message: message, metadata: incoming, conn: conn,
	})
}

// seen returns the calls of a method, and the messages of a stream, that the proxy has got.
func (p *fakeProxy) seen(name string) []call {
	synctest.Wait()
	p.mu.Lock()
	defer p.mu.Unlock()
	var seen []call
	for _, c := range p.calls {
		if c.name == name {
			seen = append(seen, c)
		}
	}
	return seen
}

// end ends the open stream of a method, with err or, when it's nil, as one that is done.
func (p *fakeProxy) end(name string, err error) {
	synctest.Wait()
	p.mu.Lock()
	end := p.ends[name]
	p.mu.Unlock()
	end <- err
}

func (p *fakeProxy) opened(name string) chan error {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.ends[name] = make(chan error, 1)
	return p.ends[name]
}

func unary[M any, PM interface {
	*M
	proto.Message
}](name string, answer func(p *fakeProxy, ctx context.Context, request PM) (proto.Message, error)) grpc.MethodDesc {
	return grpc.MethodDesc{
		MethodName: name,
		Handler: func(srv any, ctx context.Context, decode func(any) error, _ grpc.UnaryServerInterceptor) (any, error) {
			request := PM(new(M))
			if err := decode(request); err != nil {
				return nil, err
			}
			p := srv.(*fakeProxy)
			p.keep(ctx, name, request)
			return answer(p, ctx, request)
		},
	}
}

// toAgent is a stream to the agent of what messages gives.
func toAgent[M proto.Message](name string, messages func(p *fakeProxy) <-chan M) grpc.StreamDesc {
	return grpc.StreamDesc{
		StreamName:    name,
		ServerStreams: true,
		Handler: func(srv any, stream grpc.ServerStream) error {
			p := srv.(*fakeProxy)
			agent := &pb.AgentInfo{}
			if err := stream.RecvMsg(agent); err != nil {
				return err
			}
			p.keep(stream.Context(), name, agent)
			if name == p.unknown {
				return status.Error(codes.Unimplemented, "unknown method "+name)
			}
			end := p.opened(name)
			for {
				select {
				case message := <-messages(p):
					if err := stream.SendMsg(message); err != nil {
						return err
					}
				case err := <-end:
					return err
				case <-stream.Context().Done():
					return stream.Context().Err()
				}
			}
		},
	}
}

func fromAgent[M any, PM interface {
	*M
	proto.Message
}](name string) grpc.StreamDesc {
	return grpc.StreamDesc{
		StreamName:    name,
		ClientStreams: true,
		Handler: func(srv any, stream grpc.ServerStream) error {
			p := srv.(*fakeProxy)
			end := p.opened(name)
			p.mu.Lock()
			stalled := p.stalled
			p.mu.Unlock()
			go func() {
				for !stalled {
					message := PM(new(M))
					if stream.RecvMsg(message) != nil {
						return
					}
					p.keep(stream.Context(), name, message)
				}
			}()
			select {
			case err := <-end:
				if err == nil {
					err = stream.SendMsg(&emptypb.Empty{})
				}
				return err
			case <-stream.Context().Done():
				return stream.Context().Err()
			}
		},
	}
}

var fakeService = grpc.ServiceDesc{
	ServiceName: pb.ServiceName,
	HandlerType: (*any)(nil),
	Methods: []grpc.MethodDesc{
		unary(connectAgent, func(p *fakeProxy, ctx context.Context, _ *emptypb.Empty) (proto.Message, error) {
			p.mu.Lock()
			defer p.mu.Unlock()
			if p.connectError != nil {
				return nil, p.connectError
			}
			if p.filterOff {
				return nil, status.Error(codes.FailedPrecondition, "the filter is off")
			}
			return &emptypb.Empty{}, grpc.SetHeader(ctx, metadata.Pairs(pb.AgentIDHeader, p.agentID))
		}),
		unary(connectAgentNoFilt, func(p *fakeProxy, _ context.Context, _ *emptypb.Empty) (proto.Message, error) {
			p.mu.Lock()
			defer p.mu.Unlock()
			if !p.filterOff {
				return nil, status.Error(codes.FailedPrecondition, "the filter is on")
			}
			return &pb.AgentInfo{AgentId: p.agentID}, nil
		}),
		unary(registerAgent, func(p *fakeProxy, _ context.Context, _ *pb.RegisterAgentRequest) (proto.Message, error) {
			p.mu.Lock()
			defer p.mu.Unlock()
			return &pb.RegisterAgentResponse{
				Valid: p.refusal == "", Reason: p.refusal, StreamKeepaliveMillis: p.keepalive,
			}, nil
		}),
		unary(registerPath, func(p *fakeProxy, _ context.Context, r *pb.RegisterPathRequest) (proto.Message, error) {
			p.mu.Lock()
			pathError := p.pathError
			p.mu.Unlock()
			if err := pathError(r.GetPath()); err != nil {
				return nil, err
			}
			p.mu.Lock()
			defer p.mu.Unlock()
			cause := p.pathCause(r.GetPath())
			return &pb.RegisterPathResponse{Valid: cause == accepted, RejectionCause: cause}, nil
		}),
		unary(sendHeartBeat, func(p *fakeProxy, ctx context.Context, _ *pb.HeartBeatRequest) (proto.Message, error) {
			p.mu.Lock()
			answer := p.heartBeat
			p.mu.Unlock()
			return answer(ctx)
		}),
	},
	Streams: []grpc.StreamDesc{
		toAgent(readRequests, func(p *fakeProxy) <-chan *pb.ScrapeRequest { return p.requests }),
		toAgent(readPathNotices, func(p *fakeProxy) <-chan *pb.PathNotice { return p.notices }),
		fromAgent[pb.ScrapeResponse](writeResponses),
		fromAgent[pb.ChunkedScrapeResponse](writeChunks),
	},
}

const (
	firstProxy  = "10.0.0.1:50051"
	secondProxy = "10.0.0.2:50051"
	thirdProxy  = "10.0.0.3:50051"
)
