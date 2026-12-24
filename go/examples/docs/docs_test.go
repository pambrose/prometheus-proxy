package docs

import (
	"testing"

	"github.com/prometheus/client_golang/prometheus"

	"github.com/pambrose/prometheus-proxy/go/agent"
)

// main and quick end the program, which fails the test, when the agent refuses their settings. startAgent only logs it,
// so the paths are given to the agent here.
func TestTheAgentTakesTheExamplesSettings(t *testing.T) {
	t.Setenv("PROMETHEUS_PROXY", "localhost:1")
	main()
	quick(t.Context())
	config := agent.Config{Proxies: []string{"localhost:1"}, Paths: paths(prometheus.NewRegistry())}
	if _, err := agent.New(config); err != nil {
		t.Error(err)
	}
}
