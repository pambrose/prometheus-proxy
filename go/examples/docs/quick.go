// Package docs holds the code the Go agent's docs show, so what they show compiles. The docs site's Go Agent page
// includes its sections, but for quick's, which the READMEs and the agent's package comment copy: the proxy's
// GoAgentDocsTest checks the copies. Command orders is the example to run.
package docs

import (
	"context"
	"log"

	"github.com/prometheus/client_golang/prometheus/promhttp"

	"github.com/pambrose/prometheus-proxy/go/agent"
)

func quick(ctx context.Context) {
	// --8<-- [start:quick]
	a, err := agent.New(agent.Config{
		Name:    "orders",
		Proxies: []string{"proxy.example.com:50051"},
		Paths:   []agent.Path{{Path: "orders_metrics", Handler: promhttp.Handler()}},
	})
	if err != nil {
		log.Fatal(err)
	}
	go a.Run(ctx)
	// --8<-- [end:quick]
}
