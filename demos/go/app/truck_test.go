package main

import (
	"bytes"
	"context"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"syscall"
	"testing"
	"testing/synctest"
	"time"

	dto "github.com/prometheus/client_model/go"
	"github.com/prometheus/common/expfmt"
)

// scrape calls a handler as the agent does for a scrape that asks for this format.
func scrape(t *testing.T, handler http.Handler, accept string) *httptest.ResponseRecorder {
	t.Helper()
	request := httptest.NewRequest(http.MethodGet, "/", nil)
	request.Header.Set("Accept", accept)
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	if response.Code != http.StatusOK {
		t.Fatalf("The scrape's status is %d: %s", response.Code, response.Body)
	}
	return response
}

func open(t *testing.T, name string) *truck {
	t.Helper()
	truck, err := newTruck(name)
	if err != nil {
		t.Fatal(err)
	}
	return truck
}

func TestOnlyATruckWithAMenuOpens(t *testing.T) {
	for name := range menus {
		open(t, name)
	}
	if _, err := newTruck("sushi"); err == nil {
		t.Error("A truck with no menu opened")
	}
}

func TestEachDishHasASeriesBeforeItsFirstOrder(t *testing.T) {
	body := scrape(t, open(t, "taco").metrics, "text/plain").Body.String()
	for _, series := range []string{`truck_orders_total{dish="taco"} 0`, `truck_orders_total{dish="burrito"} 0`} {
		if !strings.Contains(body, series) {
			t.Errorf("The scrape lacks %s:\n%s", series, body)
		}
	}
}

// What `demo.sh histogram` shows: text has only the classic histogram, and protobuf the native one too.
func TestOrderTimesAreAClassicHistogramInTextAndANativeOneInProtobuf(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		truck := open(t, "pizza")
		for _, dish := range truck.menu {
			truck.cook(dish)
		}

		text := scrape(t, truck.metrics, "text/plain").Body.String()
		for _, line := range []string{`truck_order_seconds_bucket{le="+Inf"} 2`, "truck_order_seconds_count 2"} {
			if !strings.Contains(text, line) {
				t.Errorf("The text lacks %s:\n%s", line, text)
			}
		}

		format := expfmt.NewFormat(expfmt.TypeProtoDelim)
		histogram := orderTimes(t, scrape(t, truck.metrics, string(format)).Body, format)
		if histogram.GetSampleCount() != 2 || len(histogram.GetPositiveSpan()) == 0 {
			t.Errorf("The protobuf's histogram isn't a native one of two orders: %v", histogram)
		}
	})
}

func orderTimes(t *testing.T, body io.Reader, format expfmt.Format) *dto.Histogram {
	t.Helper()
	decoder := expfmt.NewDecoder(body, format)
	for {
		var family dto.MetricFamily
		if err := decoder.Decode(&family); errors.Is(err, io.EOF) {
			t.Fatal("The scrape has no truck_order_seconds")
		} else if err != nil {
			t.Fatal(err)
		}
		if family.GetName() == "truck_order_seconds" {
			return family.GetMetric()[0].GetHistogram()
		}
	}
}

func TestAClosingTruckServesTheOrdersItHas(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		truck := open(t, "noodle")
		ctx, cancel := context.WithTimeout(t.Context(), time.Minute)
		defer cancel()
		truck.sell(ctx)

		body := scrape(t, truck.metrics, "text/plain").Body.String()
		if strings.Contains(body, "truck_order_seconds_count 0\n") {
			t.Errorf("The truck served nobody in a minute:\n%s", body)
		}
		// Longer than any order takes, so one still cooking would be served by now
		time.Sleep(time.Minute)
		if after := scrape(t, truck.metrics, "text/plain").Body.String(); after != body {
			t.Errorf("The truck closed with orders cooking. Its metrics went from\n%s\nto\n%s", body, after)
		}
	})
}

// The whole program, with a proxy that isn't there: the agent takes its settings, and the truck sells without it, and
// closes on a SIGTERM. main exits, which fails the test, when either refuses its settings.
func TestTheTruckRunsWithoutItsProxy(t *testing.T) {
	t.Setenv("TRUCK", "taco")
	t.Setenv("PROMETHEUS_PROXY", "localhost:1")
	logged := &log{lines: make(chan string, 100)}
	before := slog.Default()
	slog.SetDefault(slog.New(slog.NewTextHandler(logged, nil)))
	defer slog.SetDefault(before)

	done := make(chan struct{})
	go func() {
		defer close(done)
		main()
	}()
	// Not sent sooner: until main listens for it, a SIGTERM would end the tests
	logged.waitFor(t, "The truck is open")
	if err := syscall.Kill(syscall.Getpid(), syscall.SIGTERM); err != nil {
		t.Fatal(err)
	}
	logged.waitFor(t, "The truck is closed")
	select {
	case <-done:
	case <-time.After(10 * time.Second):
		t.Fatal("main didn't return once the truck had closed")
	}
}

// A log whose lines a test can wait for.
type log struct{ lines chan string }

func (l *log) Write(line []byte) (int, error) {
	l.lines <- string(bytes.TrimSpace(line))
	return len(line), nil
}

func (l *log) waitFor(t *testing.T, text string) {
	t.Helper()
	timeout := time.After(10 * time.Second)
	for {
		select {
		case line := <-l.lines:
			if strings.Contains(line, text) {
				return
			}
		case <-timeout:
			t.Fatalf("The program didn't log %q", text)
		}
	}
}
