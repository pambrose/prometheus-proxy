package main

import (
	"log/slog"
	"math/rand/v2"
	"net/http"
	"sync"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
	"github.com/prometheus/client_golang/prometheus/promhttp"
)

// A fridge answers the scrapes of the truck's fridge path. It reads its sensor for each one, so a broken sensor breaks
// the handler: the agent then fails that scrape, and nothing else.
// --8<-- [start:fridge]
type fridge struct {
	sensor  *sensor
	celsius prometheus.Gauge
	metrics http.Handler
}

func (f *fridge) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	f.celsius.Set(f.sensor.read()) // Panics, or never returns, when broken
	f.metrics.ServeHTTP(w, r)
}

// --8<-- [end:fridge]

func newFridge() *fridge {
	registry := prometheus.NewRegistry()
	return &fridge{
		sensor: &sensor{state: working, changed: make(chan struct{})},
		celsius: promauto.With(registry).NewGauge(prometheus.GaugeOpts{
			Name: "truck_fridge_celsius",
			Help: "The temperature in the truck's fridge.",
		}),
		metrics: promhttp.HandlerFor(registry, promhttp.HandlerOpts{}),
	}
}

// What state a sensor is in: working, or broken one of the two ways code a handler calls can be.
type state string

const (
	working   state = "working"
	unplugged state = "unplugged" // A read panics
	stuck     state = "stuck"     // A read doesn't return, whatever its caller's deadline, until the state changes
)

// A sensor is the fridge's thermometer, working until set says otherwise.
type sensor struct {
	mu      sync.Mutex
	state   state
	changed chan struct{} // Closed as the state changes, and replaced
}

func (s *sensor) set(state state) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if state == s.state {
		return
	}
	slog.Info("The fridge's sensor has changed", "sensor", state)
	s.state = state
	close(s.changed)
	s.changed = make(chan struct{})
}

// read returns the temperature in the fridge, about 4°C.
func (s *sensor) read() float64 {
	s.mu.Lock()
	state, changed := s.state, s.changed
	s.mu.Unlock()
	switch state {
	case unplugged:
		panic("the fridge's sensor is unplugged")
	case stuck:
		<-changed
	}
	return 4 + rand.Float64() - 0.5
}
