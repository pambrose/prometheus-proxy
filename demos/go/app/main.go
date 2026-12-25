// Command foodtruck is one of the Go demo's food trucks: it sells the dishes on its menu, and has no HTTP server. The
// agent embedded in it connects out to a Prometheus Proxy, and answers Prometheus's scrapes with the handlers below.
//
// TRUCK names the truck: taco, pizza, or noodle. agent.ConfigFromEnv reads the proxy and the token, and gRPC, under the
// agent, HTTPS_PROXY.
package main

import (
	"context"
	"log/slog"
	"os"
	"os/signal"
	"sync"
	"syscall"

	"github.com/pambrose/prometheus-proxy/go/agent"
)

// The website's Go Demo page shows main, from here to the end marker.
// --8<-- [start:main]
func main() {
	// Done when the truck is told to stop
	ctx, stop := signal.NotifyContext(
		context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	name := os.Getenv("TRUCK")
	truck, err := newTruck(name)
	if err != nil {
		fail("The truck can't open", err)
	}
	fridge := newFridge()
	watchForFaults(ctx, fridge.sensor)

	// The proxy and the token, from the environment
	config, err := agent.ConfigFromEnv()
	if err != nil {
		fail("The agent's settings can't be used", err)
	}
	labels := map[string]string{"truck": name}
	config.Name = name + "-truck"
	config.Paths = []agent.Path{
		{Path: name + "_truck_metrics", Handler: truck.metrics, Labels: labels},
		{Path: name + "_truck_fridge", Handler: fridge, Labels: labels},
	}
	a, err := agent.New(config)
	if err != nil {
		fail("The agent can't start", err)
	}

	// The agent runs beside the truck, and stops when it does
	var running sync.WaitGroup
	running.Go(func() { _ = a.Run(ctx) })

	truck.sell(ctx)
	running.Wait()
}

// --8<-- [end:main]

func fail(what string, err error) {
	slog.Error(what, "error", err)
	os.Exit(1)
}

// watchForFaults breaks the fridge's sensor, and fixes it, when `demo.sh fridge` sends the truck a signal. There's no
// other way in: the truck has no port, and its image no shell.
func watchForFaults(ctx context.Context, sensor *sensor) {
	asked := make(chan os.Signal, 1)
	signal.Notify(asked, syscall.SIGUSR1, syscall.SIGUSR2, syscall.SIGHUP)
	go func() {
		defer signal.Stop(asked)
		for {
			select {
			case <-ctx.Done():
				return
			case ask := <-asked:
				switch ask {
				case syscall.SIGUSR1:
					sensor.set(unplugged)
				case syscall.SIGUSR2:
					sensor.set(stuck)
				default:
					sensor.set(working)
				}
			}
		}
	}()
}
