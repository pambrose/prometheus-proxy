package agent

import (
	"context"
	"errors"
	"net"
	"sync"
	"sync/atomic"

	"google.golang.org/grpc/credentials"
)

var errRetired = errors.New("the connection to the proxy takes no more calls")

// binding keeps an attempt's calls on the connection the agent got its ID on. A connection can stop taking calls while
// its open streams go on: a proxy retires one so at its maxConnectionAgeSecs. gRPC then dials again for the next call by
// itself, but a proxy with its transport filter on refuses the agent's ID on another connection, and counts the call as
// one agent posing as another.
//
// It's the channel's credentials, since their handshake comes before anything is sent. A dialer of the agent's would do
// too, but gRPC pays no attention to HTTPS_PROXY for a channel that has one.
type binding struct {
	credentials.TransportCredentials
	bound   atomic.Bool
	retired chan struct{} // Closed once the channel has been refused another connection
	retire  sync.Once
}

func newBinding(transport credentials.TransportCredentials) *binding {
	return &binding{TransportCredentials: transport, retired: make(chan struct{})}
}

// bind refuses the channel any more connections than the one it has.
func (b *binding) bind() { b.bound.Store(true) }

func (b *binding) ClientHandshake(
	ctx context.Context, authority string, conn net.Conn,
) (net.Conn, credentials.AuthInfo, error) {
	if !b.bound.Load() {
		return b.TransportCredentials.ClientHandshake(ctx, authority, conn)
	}
	// gRPC can dial two of a name's addresses at once, and calls the other off once it has a connection
	if ctx.Err() == nil {
		b.retire.Do(func() { close(b.retired) })
	}
	return nil, nil, errRetired
}

// wait returns once the connection takes no more calls, or ctx is done.
func (b *binding) wait(ctx context.Context) error {
	select {
	case <-b.retired:
		return errRetired
	case <-ctx.Done():
		return ctx.Err()
	}
}
