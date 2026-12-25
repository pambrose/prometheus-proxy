package main

import (
	"context"
	"fmt"
	"log/slog"
	"math"
	"math/rand/v2"
	"net/http"
	"sync"
	"time"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
	"github.com/prometheus/client_golang/prometheus/promhttp"
)

// A dish on a truck's menu, and how long an order of it takes on average.
type dish struct {
	name string
	mean time.Duration
}

// What each truck sells. The dishes' times lie apart, which the heatmap of order times shows as bands.
var menus = map[string][]dish{
	"taco":   {{"taco", 300 * time.Millisecond}, {"burrito", 700 * time.Millisecond}},
	"pizza":  {{"slice", 500 * time.Millisecond}, {"whole pizza", 4 * time.Second}},
	"noodle": {{"dumplings", 900 * time.Millisecond}, {"ramen", 2 * time.Second}},
}

// The time between two customers, on average.
const betweenCustomers = 400 * time.Millisecond

// A truck sells the dishes on its menu, and records each order in a registry that metrics serves.
type truck struct {
	name    string
	menu    []dish
	metrics http.Handler

	orders  *prometheus.CounterVec
	seconds prometheus.Histogram
	cooking prometheus.Gauge
}

func newTruck(name string) (*truck, error) {
	menu, ok := menus[name]
	if !ok {
		return nil, fmt.Errorf("TRUCK is %q, not taco, pizza, or noodle", name)
	}
	registry := prometheus.NewRegistry()
	metrics := promauto.With(registry)
	t := &truck{
		name:    name,
		menu:    menu,
		metrics: promhttp.HandlerFor(registry, promhttp.HandlerOpts{}),
		orders: metrics.NewCounterVec(prometheus.CounterOpts{
			Name: "truck_orders_total",
			Help: "Orders the truck has served, by dish.",
		}, []string{"dish"}),
		// Both forms of a histogram. The text format has only the classic one, a series for each bucket below. Protobuf
		// has the native one too, a single series, whose buckets each reach at most 10% past the one before.
		seconds: metrics.NewHistogram(prometheus.HistogramOpts{
			Name:                            "truck_order_seconds",
			Help:                            "How long the truck took to serve an order.",
			Buckets:                         []float64{0.25, 0.5, 1, 2, 4, 8},
			NativeHistogramBucketFactor:     1.1,
			NativeHistogramMaxBucketNumber:  160,
			NativeHistogramMinResetDuration: time.Hour,
		}),
		cooking: metrics.NewGauge(prometheus.GaugeOpts{
			Name: "truck_orders_cooking",
			Help: "Orders being cooked now.",
		}),
	}
	// Each dish's series starts at zero, so rate() has it from the first scrape
	for _, dish := range menu {
		t.orders.WithLabelValues(dish.name)
	}
	return t, nil
}

// sell serves customers until ctx is done, then returns once the orders being cooked are served.
func (t *truck) sell(ctx context.Context) {
	slog.Info("The truck is open", "truck", t.name)
	var cooking sync.WaitGroup
	served := func() { slog.Info("The truck is closed, its last orders served", "truck", t.name) }
	defer served()
	defer cooking.Wait()
	for {
		// Customers come one by one, at random
		select {
		case <-ctx.Done():
			slog.Info("Closing: the truck serves the orders it has, and takes no more", "truck", t.name)
			return
		case <-time.After(time.Duration(rand.ExpFloat64() * float64(betweenCustomers))):
		}
		// Seven in ten want the quicker dish
		order := t.menu[0]
		if rand.IntN(10) >= 7 {
			order = t.menu[1]
		}
		cooking.Go(func() { t.cook(order) })
	}
}

func (t *truck) cook(order dish) {
	t.cooking.Inc()
	defer t.cooking.Dec()
	// Within about a quarter of the mean, two orders in three
	took := time.Duration(float64(order.mean) * math.Exp(rand.NormFloat64()*0.25))
	time.Sleep(took)
	t.orders.WithLabelValues(order.name).Inc()
	t.seconds.Observe(took.Seconds())
}
