# The Go Agent

A Go program runs the agent in-process: it connects out to the proxy, and answers each scrape by calling the program's
metrics `http.Handler`, so the program opens no port. It's a smaller agent than the JVM's, with settings in code alone:
no config file, HOCON key, or option applies to it. The page is [Go Agent](https://prometheus-proxy.com/go-agent/).

Add it with `go get github.com/pambrose/prometheus-proxy/go/agent`. Name the package, ending in `/go/agent`, as here: a
`go get` of the module alone, `…/prometheus-proxy/go`, leaves a program that doesn't build. It needs Go 1.26 or later.
The module is v0, versioned apart from the proxy, and works with released proxies.

## A Program with No HTTP Server

<!-- snippet: go/examples/docs/worker.go:worker -->
```go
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
```

`New` refuses settings with no proxy. For a program that also runs where there's none, as on a developer's machine:

<!-- snippet: go/examples/docs/optional.go:optional -->
```go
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
```

- **`Run` blocks until its context is done,** reconnecting every 3 seconds for as long as it takes. Its only error is
  that the agent is already running.
- **To stop the agent, cancel that context.** The proxy drops the agent's paths at once, and `Run` returns nil within
  moments, whatever a handler is doing, so a program can wait for it before it exits. For metrics that can be scraped
  until the last job is done, give `Run` a context of its own, cancelled after the work.
- **`Connected()` and `ProxyEndpoint()`** give the agent's connection, for a health check that never fails the program.
- **A handler that panics or hangs** fails only its scrape. So does an answer cut short, whose body isn't as long as its
  `Content-Length`, and a compressed one, since the agent asks for no `Content-Encoding`.

## Settings

`Config`'s fields. `Proxies` and `Paths` are required:

| Field                  | Default                 | What it sets                                                                                                                                         |
|:-----------------------|:------------------------|:-----------------------------------------------------------------------------------------------------------------------------------------------------|
| `Name`                 | `Unnamed-` and the host | The agent's name on the proxy's dashboard                                                                                                            |
| `Proxies`              |                         | A `[]string` of the proxies' agent ports, each `host:port`, or `host` for port 50051, in order of preference for failover                            |
| `Paths`                |                         | A `[]Path`, each with its `Path` (one segment), its `Handler` (an `http.Handler`), and `Labels` (a `map[string]string`, for the proxy's service discovery) |
| `Token`                |                         | The agent's token                                                                                                                                    |
| `TLS`                  | `nil`, plaintext        | A `*tls.Config`                                                                                                                                      |
| `Consolidated`         | `false`                 | Whether other agents that set it too can serve the same paths                                                                                        |
| `ScrapeTimeout`        | 15 seconds              | The longest a scrape may take, a `time.Duration`                                                                                                     |
| `MaxConcurrentScrapes` | 4                       | How many scrapes run at once                                                                                                                         |
| `Logger`               | `slog.Default()`        | A `*slog.Logger`                                                                                                                                     |

`ConfigFromEnv` sets three of them from the environment, and leaves a field empty when its variable is unset or blank:

- `PROMETHEUS_PROXY` sets `Proxies`, separated by commas.
- `PROMETHEUS_AGENT_TOKEN` sets `Token`.
- `PROMETHEUS_PROXY_CERT`, the CA's certificate as PEM or its base64, sets `TLS`.
- `PROMETHEUS_PROXY_AUTHORITY` is the name to check the proxy's certificate for, read only with the certificate.
  **Unset, it's `prometheus-proxy`, not the host the agent dials.** For a certificate issued to the proxy's host name,
  set it to that name. Or, in code, when `config.TLS` isn't nil, set `config.TLS.ServerName = ""`, which checks for the
  host the agent dials.

For a proxy whose certificate a public CA issued, set `config.TLS = &tls.Config{}`. For mutual TLS, add the agent's
certificate to `config.TLS.Certificates`.

## Replicas

The last agent of an identity to register a path takes it over. The one that had it waits, and takes it back once no
agent serves it. An agent whose token is another identity's (`proxy.auth`) is refused the path while it's served. So
only one of several replicas is scraped at a path they share. Give each replica a path of its own, such as
`"worker_" + host + "_metrics"` with `os.Hostname()`'s host, and have Prometheus find the paths with `http_sd_configs`
from the proxy's service discovery ([standalone.md](standalone.md) has both sides' settings). Or set `Consolidated` in
all of them, and give each one's series a label that tells them apart, since the proxy joins their answers into one
scrape.

At a path two of them serve in turn, as in a deploy, the metrics need that label too: without it, Prometheus counts
events twice when the path goes back to the first.

## What It Leaves Out

Scraping a URL, metric filters, target discovery, a dashboard, the `agent_*` metrics, and tracing. Run a standalone
agent beside the program for any of those ([standalone.md](standalone.md)).

## Check It Works

The program's log says `INFO The agent is connected proxy=localhost:50051`, then how many paths it serves, and
`curl -i http://localhost:8080/worker_metrics` on the proxy answers 200. When it doesn't:

| The log line                                              | What to do                                                                                                                                                    |
|:----------------------------------------------------------|:--------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `The agent isn't connected to its proxy, and tries again` | Read its `error`: `connection refused` or a timeout is the address or a firewall, `produced zero addresses` a host name DNS doesn't know, `error reading server preface` most often a proxy that expects TLS from an agent without it, or else the wrong port, `network is unreachable` only the last address tried of a name with several, often an IPv6 one, so try the proxy's IPv4 address to see the real reason, `Unauthenticated` the token, `x509` the certificate or the name it's checked for |
| `The proxy refused a path`                                | Its `reason` says why, and `retried` whether the agent tries again by itself                                                                                  |
| `Another agent took a path, which this one takes back once it's free` | Its `by` names the agent. Expect it in a deploy, and see [Replicas](#replicas) |
| `A scrape failed`                                         | Its `status` and `reason` say what became of the handler, and its `cause` has the start of what one that answered with an error wrote                         |

The same failure within 10 minutes is logged at DEBUG, but for a failed scrape and a path another agent took, which are
always a WARN.
