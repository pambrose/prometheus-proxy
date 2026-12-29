package agent

import (
	"context"
	"errors"
	"net"
	"sync/atomic"

	"google.golang.org/grpc/credentials"
)

var errRetired = errors.New("the connection to the proxy takes no more calls")

// binding keeps an attempt's calls on the connection the agent got its ID on. A connection can stop taking calls while
// its open streams go on: a proxy retires one so at its maxConnectionAgeSecs. gRPC then dials again for the next call by
// itself, but a proxy with its transport filter on refuses the agent's ID on another connection, and counts the call as
// one agent posing as another.
//
// It's the channel's credentials, since their handshake comes before anything is sent, and after the dial, so it also
// refuses a connection that was being dialed as the agent got its ID. A dialer would let that one through.
type binding struct {
	credentials.TransportCredentials
	bound  atomic.Bool
	retire context.CancelCauseFunc // Ends the attempt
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
		b.retire(errRetired)
	}
	return nil, nil, errRetired
}
