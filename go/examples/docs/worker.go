package docs

// --8<-- [start:worker]
import (
	"context"
	"log"
	"os"
	"os/signal"
	"syscall"

	"github.com/prometheus/client_golang/prometheus/promhttp"

	"github.com/pambrose/prometheus-proxy/go/agent"
)

// A worker with no HTTP server: for each scrape, the agent calls the
// Prometheus client's handler in the program.
func main() {
	// Done when the program is told to stop
	ctx, stop := signal.NotifyContext(
		context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	// The proxy, from PROMETHEUS_PROXY, and how to reach it
	config, err := agent.ConfigFromEnv()
	if err != nil {
		log.Fatal(err)
	}
	config.Name = "worker"
	config.Paths = []agent.Path{
		{Path: "worker_metrics", Handler: promhttp.Handler()},
	}
	a, err := agent.New(config)
	if err != nil {
		log.Fatal(err)
	}
	go a.Run(ctx)

	work(ctx)
}

// --8<-- [end:worker]

func work(context.Context) {}
