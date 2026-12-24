package pb

import (
	"testing"

	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/reflect/protodesc"
	"google.golang.org/protobuf/reflect/protoregistry"
	"google.golang.org/protobuf/types/descriptorpb"
)

// Every message a program links is registered by its full name, and a second of the same name panics as the program
// starts. The proxy's proto has no package, so its messages' names are ones a program could have too, AgentInfo among
// them: generated as they are, the agent couldn't be linked beside those (see generate.sh).
func TestAProgramCanHaveMessagesOfTheSameNames(t *testing.T) {
	file := &descriptorpb.FileDescriptorProto{Name: proto.String("proxy_service.proto"), Syntax: proto.String("proto3")}
	messages := File_prometheus_proxy_goagent_proxy_service_proto.Messages()
	for i := range messages.Len() {
		file.MessageType = append(file.MessageType,
			&descriptorpb.DescriptorProto{Name: proto.String(string(messages.Get(i).Name()))})
	}
	if len(file.MessageType) < 10 {
		t.Fatalf("found only %d messages", len(file.MessageType))
	}
	programs, err := protodesc.NewFile(file, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := protoregistry.GlobalFiles.RegisterFile(programs); err != nil {
		t.Error(err)
	}
}
