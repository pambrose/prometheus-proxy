package docs

import (
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promhttp"

	"github.com/pambrose/prometheus-proxy/go/agent"
)

// --8<-- [start:paths]
// The default registry's metrics at one path, and another registry's at a
// second, each labeled with the team that reads it.
func paths(billing *prometheus.Registry) []agent.Path {
	return []agent.Path{
		{
			Path:    "orders_metrics",
			Handler: promhttp.Handler(),
			Labels:  map[string]string{"team": "orders"},
		},
		{
			Path:    "billing_metrics",
			Handler: promhttp.HandlerFor(billing, promhttp.HandlerOpts{}),
			Labels:  map[string]string{"team": "billing"},
		},
	}
}

// --8<-- [end:paths]
