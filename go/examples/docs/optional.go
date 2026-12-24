package docs

// --8<-- [start:optional]
import (
	"context"
	"log/slog"

	"github.com/pambrose/prometheus-proxy/go/agent"
)

// startAgent runs the agent until ctx is done, where there's a proxy and the
// settings work. The program goes on either way.
func startAgent(ctx context.Context, config agent.Config) {
	if len(config.Proxies) == 0 {
		slog.Info("No proxy is set, so the Prometheus agent stays off")
		return
	}
	a, err := agent.New(config)
	if err != nil {
		slog.Error("The Prometheus agent stays off", "error", err)
		return
	}
	go a.Run(ctx)
}

// --8<-- [end:optional]
