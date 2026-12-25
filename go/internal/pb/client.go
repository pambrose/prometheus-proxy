// Package pb has the messages an agent and the proxy send each other, generated from the proxy's proto, and the calls
// that carry them.
//
// Regenerate the messages with `make go-proto` (see generate.sh, which says why they have a package and the proto
// doesn't).
package pb

import (
	"context"

	"google.golang.org/grpc"
	"google.golang.org/grpc/metadata"
	"google.golang.org/protobuf/types/known/emptypb"
)

// AgentIDHeader is the response header of ConnectAgent that holds the agent's ID.
const AgentIDHeader = "agent-id"

// AgentTokenHeader is the request header of every call that holds the agent's token, when it has one.
const AgentTokenHeader = "agent-token"

// ServiceName is the name the proxy serves its calls under: the proto's service, which is in no package.
const ServiceName = "ProxyService"

// Client makes the calls an agent makes to the proxy, on one connection.
type Client struct {
	conn grpc.ClientConnInterface
}

// NewClient returns a Client that makes its calls on conn.
func NewClient(conn grpc.ClientConnInterface) Client {
	return Client{conn: conn}
}

// ConnectAgent asks a proxy with its transport filter on for the agent's ID, which comes in a header, and is blank when
// there was none.
func (c Client) ConnectAgent(ctx context.Context) (string, error) {
	var header metadata.MD
	if err := c.conn.Invoke(ctx, path("connectAgent"), &emptypb.Empty{}, &emptypb.Empty{}, grpc.Header(&header)); err != nil {
		return "", err
	}
	if ids := header.Get(AgentIDHeader); len(ids) > 0 {
		return ids[0], nil
	}
	return "", nil
}

// ConnectAgentWithTransportFilterDisabled asks a proxy with its transport filter off for the agent's ID.
func (c Client) ConnectAgentWithTransportFilterDisabled(ctx context.Context) (string, error) {
	answer := &AgentInfo{}
	err := c.conn.Invoke(ctx, path("connectAgentWithTransportFilterDisabled"), &emptypb.Empty{}, answer)
	return answer.GetAgentId(), err
}

// RegisterAgent tells the proxy who the agent is.
func (c Client) RegisterAgent(ctx context.Context, request *RegisterAgentRequest) (*RegisterAgentResponse, error) {
	answer := &RegisterAgentResponse{}
	return answer, c.conn.Invoke(ctx, path("registerAgent"), request, answer)
}

// RegisterPath asks the proxy to send the agent the scrapes of a path.
func (c Client) RegisterPath(ctx context.Context, request *RegisterPathRequest) (*RegisterPathResponse, error) {
	answer := &RegisterPathResponse{}
	return answer, c.conn.Invoke(ctx, path("registerPath"), request, answer)
}

// SendHeartBeat tells the proxy the agent is still there.
func (c Client) SendHeartBeat(ctx context.Context, request *HeartBeatRequest) (*HeartBeatResponse, error) {
	answer := &HeartBeatResponse{}
	return answer, c.conn.Invoke(ctx, path("sendHeartBeat"), request, answer)
}

// ReadRequests opens the stream the proxy sends its scrape requests on.
func (c Client) ReadRequests(ctx context.Context, agent *AgentInfo) (grpc.ServerStreamingClient[ScrapeRequest], error) {
	return read[ScrapeRequest](ctx, c.conn, "readRequestsFromProxy", agent)
}

// ReadPathNotices opens the stream the proxy says on which of the agent's paths other agents have taken, and which of
// those are free again. A proxy older than the notices ends it as Unimplemented.
func (c Client) ReadPathNotices(ctx context.Context, agent *AgentInfo) (grpc.ServerStreamingClient[PathNotice], error) {
	return read[PathNotice](ctx, c.conn, "readPathNoticesFromProxy", agent)
}

func read[M any](
	ctx context.Context, conn grpc.ClientConnInterface, method string, agent *AgentInfo,
) (grpc.ServerStreamingClient[M], error) {
	stream, err := conn.NewStream(ctx, &grpc.StreamDesc{ServerStreams: true}, path(method))
	if err != nil {
		return nil, err
	}
	messages := &grpc.GenericClientStream[AgentInfo, M]{ClientStream: stream}
	if err := messages.SendMsg(agent); err != nil {
		return nil, err
	}
	return messages, messages.CloseSend()
}

// WriteResponses opens the stream the agent sends each ScrapeResponse on.
func (c Client) WriteResponses(ctx context.Context) (grpc.ClientStream, error) {
	return c.conn.NewStream(ctx, &grpc.StreamDesc{ClientStreams: true}, path("writeResponsesToProxy"))
}

// WriteChunkedResponses opens the stream the agent sends each ChunkedScrapeResponse on.
func (c Client) WriteChunkedResponses(ctx context.Context) (grpc.ClientStream, error) {
	return c.conn.NewStream(ctx, &grpc.StreamDesc{ClientStreams: true}, path("writeChunkedResponsesToProxy"))
}

func path(method string) string {
	return "/" + ServiceName + "/" + method
}
