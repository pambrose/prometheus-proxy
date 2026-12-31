package pb

import (
	"google.golang.org/grpc/mem"
	"google.golang.org/protobuf/proto"
)

// Codec writes and reads an agent's messages, for its calls to name. gRPC has one codec for the whole program, and the
// program can replace it with one that takes only messages of its own, such as vtprotobuf's.
type Codec struct{}

// Name is blank so that a call's content type stays application/grpc, which a gateway's rule may expect.
func (Codec) Name() string { return "" }

// Marshal writes a message as gRPC's codec does, a large one to a buffer gRPC uses again.
func (Codec) Marshal(v any) (mem.BufferSlice, error) {
	message := v.(proto.Message)
	size := proto.Size(message)
	options := proto.MarshalOptions{UseCachedSize: true}
	if mem.IsBelowBufferPoolingThreshold(size) {
		data, err := options.Marshal(message)
		return mem.BufferSlice{mem.SliceBuffer(data)}, err
	}
	pool := mem.DefaultBufferPool()
	buffer := pool.Get(size)
	if _, err := options.MarshalAppend((*buffer)[:0], message); err != nil {
		pool.Put(buffer)
		return nil, err
	}
	return mem.BufferSlice{mem.NewBuffer(buffer, pool)}, nil
}

// Unmarshal reads a message.
func (Codec) Unmarshal(data mem.BufferSlice, v any) error {
	buffer := data.MaterializeToBuffer(mem.DefaultBufferPool())
	defer buffer.Free()
	return proto.Unmarshal(buffer.ReadOnlyData(), v.(proto.Message))
}
