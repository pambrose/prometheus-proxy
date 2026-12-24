// Command orders is a program with no HTTP server, whose metrics Prometheus scrapes through a Prometheus Proxy. It
// takes the proxy from PROMETHEUS_PROXY, and the rest of what agent.ConfigFromEnv reads:
//
//	PROMETHEUS_PROXY=localhost:50051 go run ./orders
//
// Prometheus then scrapes /orders_metrics on the proxy.
package main

import (
	"context"
	"log/slog"
	"math/rand/v2"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
	"github.com/prometheus/client_golang/prometheus/promhttp"

	"github.com/pambrose/prometheus-proxy/go/agent"
)

var (
	orders = promauto.NewCounter(prometheus.CounterOpts{
		Name: "orders_total",
		Help: "Orders filled.",
	})
	// A native histogram, which Prometheus reads only in protobuf: the agent serves whichever format a scrape asks for
	duration = promauto.NewHistogram(prometheus.HistogramOpts{
		Name:                        "order_duration_seconds",
		Help:                        "How long an order took to fill.",
		NativeHistogramBucketFactor: 1.1,
	})
)

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	config, err := agent.ConfigFromEnv()
	if err != nil {
		slog.Error("The agent's settings can't be used", "error", err)
		os.Exit(1)
	}
	config.Name = "orders"
	config.Paths = []agent.Path{{Path: "orders_metrics", Handler: promhttp.Handler()}}
	a, err := agent.New(config)
	if err != nil {
		slog.Error("The agent can't start", "error", err)
		os.Exit(1)
	}
	stopped := make(chan struct{})
	go func() {
		defer close(stopped)
		_ = a.Run(ctx)
	}()

	fillOrders(ctx)
	<-stopped // So the proxy sees the agent leave, rather than a connection that drops
}

func fillOrders(ctx context.Context) {
	for {
		took := time.Duration(50+rand.IntN(200)) * time.Millisecond
		select {
		case <-time.After(took):
			orders.Inc()
			duration.Observe(took.Seconds())
		case <-ctx.Done():
			return
		}
	}
}
