package pb

import "testing"

// Every message a program links is registered by its full name, and a second of the same name panics as the program
// starts (see generate.sh).
func TestTheMessagesNamesAreInAPackage(t *testing.T) {
	if got := File_prometheus_proxy_goagent_proxy_service_proto.Package(); got != "prometheus_proxy.goagent" {
		t.Errorf("the messages are in the package %q", got)
	}
}
