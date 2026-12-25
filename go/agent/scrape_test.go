package agent

import (
	"bytes"
	"context"
	"errors"
	"io"
	"log/slog"
	"math"
	"net/http"
	"runtime"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/pambrose/prometheus-proxy/go/internal/pb"
)

func TestTextOnlyAccept(t *testing.T) {
	const (
		protobuf = "application/vnd.google.protobuf;proto=io.prometheus.client.MetricFamily;encoding=delimited;q=0.6"
		metrics  = "application/openmetrics-text;version=1.0.0;escaping=allow-utf-8;q=0.5"
		text     = "text/plain;version=0.0.4;q=0.3"
	)
	for given, want := range map[string]string{
		"":                                     "",
		protobuf:                               "",
		protobuf + "," + metrics + "," + text:  metrics + "," + text,
		protobuf + ", " + text + ", */*;q=0.1": text + ",*/*;q=0.1",
		"TEXT/PLAIN":                           "TEXT/PLAIN",
		// Spring Boot answers it in protobuf
		"application/*," + text: text,
		// The Prometheus Java client looks for the type anywhere in the header
		"text/plain;x=application/vnd.google.Protobuf": "",
		"application/json, text/html":                  "",
	} {
		if got := textOnlyAccept(given); got != want {
			t.Errorf("%q: got %q, want %q", given, got, want)
		}
	}
}

// An agent that serves handler at the path "metrics", and what it logs.
func serving(t *testing.T, handler http.HandlerFunc) (*Agent, *bytes.Buffer) {
	t.Helper()
	var logged bytes.Buffer
	return newAgent(t, Config{
		Proxies: []string{"localhost"},
		Paths:   []Path{{Path: "metrics", Handler: handler}},
		Logger:  slog.New(slog.NewTextHandler(&logged, &slog.HandlerOptions{Level: slog.LevelDebug})),
	}), &logged
}

func scrapeOf(path string) *pb.ScrapeRequest {
	return &pb.ScrapeRequest{Path: path, ScrapeId: 1}
}

func TestAHandlerSeesTheScrape(t *testing.T) {
	const (
		text     = "text/plain;version=0.0.4;q=0.3"
		protobuf = "application/vnd.google.protobuf;proto=io.prometheus.client.MetricFamily;q=0.6"
	)
	for name, c := range map[string]struct {
		protobuf   bool
		wantAccept string
	}{
		"for a proxy that can carry protobuf": {true, protobuf + "," + text},
		"for one that can't":                  {false, text},
	} {
		t.Run(name, func(t *testing.T) {
			var seen *http.Request
			a, _ := serving(t, func(_ http.ResponseWriter, r *http.Request) { seen = r })
			request := scrapeOf("metrics")
			request.EncodedQueryParams = "name%5B%5D=up&name%5B%5D=a%26b"
			request.Accept = protobuf + "," + text
			request.AuthHeader = "Basic secret"
			request.ScrapeTimeoutMillis = 2500
			request.Protobuf = c.protobuf
			a.scrape(t.Context(), request, time.Now())

			if seen == nil {
				t.Fatal("the handler wasn't called")
			}
			if got := seen.URL.Query()["name[]"]; !slices.Equal(got, []string{"up", "a&b"}) {
				t.Errorf("got the names %q", got)
			}
			if seen.Method != http.MethodGet || seen.URL.Path != "/metrics" || seen.Host == "" || seen.Body == nil ||
				seen.RequestURI != "/metrics?name%5B%5D=up&name%5B%5D=a%26b" {
				t.Errorf("got %s %s for %q, as %s", seen.Method, seen.URL, seen.Host, seen.RequestURI)
			}
			for header, want := range map[string]string{
				"Accept": c.wantAccept, "Authorization": "Basic secret", "X-Prometheus-Scrape-Timeout-Seconds": "2.5",
			} {
				if got := seen.Header.Get(header); got != want {
					t.Errorf("got %s %q, want %q", header, got, want)
				}
			}
		})
	}
}

func TestAHandlerIsNotTold(t *testing.T) {
	var seen *http.Request
	a, _ := serving(t, func(_ http.ResponseWriter, r *http.Request) { seen = r })
	request := scrapeOf("metrics")
	request.Accept = "application/json"
	a.scrape(t.Context(), request, time.Now())
	if seen == nil {
		t.Fatal("the handler wasn't called")
	}
	// An empty Accept takes nothing, where none takes anything
	for _, header := range []string{"Accept", "Authorization"} {
		if values, ok := seen.Header[header]; ok {
			t.Errorf("got %s %q, though the scrape gave none a handler can use", header, values)
		}
	}
}

func TestAScrapeAnswersAsItsHandlerDoes(t *testing.T) {
	for name, c := range map[string]struct {
		handler     http.HandlerFunc
		status      int
		contentType string
		text        string
	}{
		"nothing written": {noMetrics, 200, defaultContentType, ""},
		"no content type": {serveUp, 200, defaultContentType, "up 1\n"},
		"several writes": {func(w http.ResponseWriter, _ *http.Request) {
			w.Header().Set("Content-Type", "application/openmetrics-text; version=1.0.0")
			_, _ = io.WriteString(w, "up 1\n")
			w.(http.Flusher).Flush()
			_, _ = io.WriteString(w, "# EOF\n")
			w.WriteHeader(500)
		}, 200, "application/openmetrics-text; version=1.0.0", "up 1\n# EOF\n"},
		"early hints": {func(w http.ResponseWriter, _ *http.Request) {
			w.WriteHeader(http.StatusEarlyHints)
			_, _ = io.WriteString(w, "up 1\n")
		}, 200, defaultContentType, "up 1\n"},
		"an error": {func(w http.ResponseWriter, _ *http.Request) {
			http.Error(w, "database password is hunter2", http.StatusInternalServerError)
		}, 500, "", ""},
	} {
		t.Run(name, func(t *testing.T) {
			a, _ := serving(t, c.handler)
			r := a.scrape(t.Context(), scrapeOf("metrics"), time.Now())
			if r.status != c.status || r.contentType != c.contentType || r.text != c.text {
				t.Errorf("got %d %q %q", r.status, r.contentType, r.text)
			}
			if strings.Contains(r.reason, "hunter2") {
				t.Errorf("the proxy is told what the handler wrote: %q", r.reason)
			}
		})
	}
}

func TestAPathTheAgentDoesNotServe(t *testing.T) {
	a, _ := serving(t, noMetrics)
	if r := a.scrape(t.Context(), scrapeOf("other"), time.Now()); r.status != http.StatusNotFound {
		t.Errorf("got %d", r.status)
	}
}

func TestOnlyADebugScrapeHasAURL(t *testing.T) {
	a, _ := serving(t, noMetrics)
	request := scrapeOf("metrics")
	if r := a.scrape(t.Context(), request, time.Now()); r.url != "" {
		t.Errorf("got the URL %q", r.url)
	}
	request.DebugEnabled = true
	if r := a.scrape(t.Context(), request, time.Now()); r.url != "in-process" {
		t.Errorf("got the URL %q", r.url)
	}
}

func TestAHandlerThatEndsBadlyFailsOnlyItsScrape(t *testing.T) {
	calls := map[string]func(){
		"panic":  func() { panic("password is hunter2") },
		"nil":    func() { panic(nil) },
		"abort":  func() { panic(http.ErrAbortHandler) },
		"goexit": func() { runtime.Goexit() },
	}
	for name, end := range calls {
		t.Run(name, func(t *testing.T) {
			ending := true
			a, logged := serving(t, func(w http.ResponseWriter, _ *http.Request) {
				_, _ = io.WriteString(w, "half 1\n")
				if ending {
					end()
				}
			})
			r := a.scrape(t.Context(), scrapeOf("metrics"), time.Now())
			if r.status != http.StatusServiceUnavailable || r.reason == "" || strings.Contains(r.reason, "hunter2") {
				t.Errorf("got %d %q", r.status, r.reason)
			}
			if name == "panic" && (!strings.Contains(logged.String(), "hunter2") ||
				!strings.Contains(logged.String(), "scrape_test.go")) {
				t.Errorf("the log doesn't say what panicked, and where: %s", logged)
			}
			ending = false
			if r := a.scrape(t.Context(), scrapeOf("metrics"), time.Now()); r.status != http.StatusOK {
				t.Errorf("then got %d %q", r.status, r.reason)
			}
		})
	}
}

func TestABodyOverTheLimitIsRefused(t *testing.T) {
	half := make([]byte, maxBodySize/2)
	for name, c := range map[string]struct {
		handler http.HandlerFunc
		status  int
	}{
		"at the limit": {func(w http.ResponseWriter, _ *http.Request) {
			_, _ = w.Write(half)
			_, _ = w.Write(half)
		}, 200},
		"over it": {func(w http.ResponseWriter, _ *http.Request) {
			for range 3 {
				_, _ = w.Write(half)
			}
		}, 413},
		"over it, with a handler that panics when a write fails": {func(w http.ResponseWriter, _ *http.Request) {
			for range 3 {
				if _, err := w.Write(half); err != nil {
					panic(err)
				}
			}
		}, 413},
	} {
		t.Run(name, func(t *testing.T) {
			a, _ := serving(t, c.handler)
			if r := a.scrape(t.Context(), scrapeOf("metrics"), time.Now()); r.status != c.status {
				t.Errorf("got %d %q, want %d", r.status, r.reason, c.status)
			}
		})
	}
}

func TestAScrapeStopsAtTheShorterTimeout(t *testing.T) {
	for name, c := range map[string]struct {
		millis int64
		want   time.Duration
	}{
		"Prometheus's":              {2500, 2500 * time.Millisecond},
		"the agent's":               {60_000, 15 * time.Second},
		"none given":                {0, 15 * time.Second},
		"a negative one":            {-1, 15 * time.Second},
		"one no Duration can count": {math.MaxInt64, 15 * time.Second},
	} {
		t.Run(name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				a, _ := serving(t, func(w http.ResponseWriter, r *http.Request) {
					<-r.Context().Done()
					_, _ = io.WriteString(w, "partial 1\n")
				})
				request := scrapeOf("metrics")
				request.ScrapeTimeoutMillis = c.millis
				started := time.Now()
				r := a.scrape(t.Context(), request, started)
				if r.status != http.StatusRequestTimeout || r.text != "" {
					t.Errorf("got %d %q", r.status, r.text)
				}
				if took := time.Since(started); took != c.want {
					t.Errorf("took %v, want %v", took, c.want)
				}
			})
		})
	}
}

// A scrape that times out lets the next one waiting start, which may be of the same path, so a handler that's stopping
// gets a moment to return before its path counts as stuck.
func TestAHandlerThatStopsWithItsScrapeLeavesItsPathServed(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var calls atomic.Int32
		a, _ := serving(t, func(_ http.ResponseWriter, r *http.Request) {
			if calls.Add(1) == 1 {
				<-r.Context().Done()
				time.Sleep(handlerStopTime / 2)
			}
		})
		if r := a.scrape(t.Context(), scrapeOf("metrics"), time.Now()); r.status != http.StatusRequestTimeout {
			t.Errorf("the scrape that timed out got %d", r.status)
		}
		if r := a.scrape(t.Context(), scrapeOf("metrics"), time.Now()); r.status != http.StatusOK {
			t.Errorf("the next got %d %q", r.status, r.reason)
		}
		time.Sleep(time.Second)
	})
}

func TestAHandlerThatDoesNotStopHoldsItsScrapeOnlyAMoment(t *testing.T) {
	for name, c := range map[string]struct {
		connected time.Duration
		want      time.Duration
	}{
		"past the scrape's timeout": {time.Hour, 15*time.Second + handlerStopTime},
		// The agent may be stopping, which waits for no handler
		"as the connection ends": {5 * time.Second, 5 * time.Second},
	} {
		t.Run(name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				a, _ := serving(t, func(http.ResponseWriter, *http.Request) { time.Sleep(time.Minute) })
				ctx, cancel := context.WithCancel(t.Context())
				defer cancel()
				time.AfterFunc(c.connected, cancel)
				started := time.Now()
				a.scrape(ctx, scrapeOf("metrics"), started)
				if took := time.Since(started); took != c.want {
					t.Errorf("took %v, want %v", took, c.want)
				}
				time.Sleep(time.Minute)
			})
		})
	}
}

// Two scrapes can be waiting on a path at once, and its handler isn't called again until both calls return.
func TestAPathIsStuckUntilEveryCallLeftBehindReturns(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var calls atomic.Int32
		a, _ := serving(t, func(http.ResponseWriter, *http.Request) {
			switch calls.Add(1) {
			case 1:
				time.Sleep(20 * time.Second)
			case 2:
				time.Sleep(40 * time.Second)
			}
		})
		started := time.Now()
		for range 2 {
			go a.scrape(t.Context(), scrapeOf("metrics"), started)
			synctest.Wait()
		}
		time.Sleep(30 * time.Second)
		asked := time.Now()
		r := a.scrape(t.Context(), scrapeOf("metrics"), asked)
		if r.status != http.StatusServiceUnavailable || time.Since(asked) != 0 || calls.Load() != 2 {
			t.Errorf("with one of two returned, got %d after %v and %d calls, want 503 at once after 2",
				r.status, time.Since(asked), calls.Load())
		}
		time.Sleep(20 * time.Second)
		if r := a.scrape(t.Context(), scrapeOf("metrics"), time.Now()); r.status != http.StatusOK {
			t.Errorf("with both returned, got %d", r.status)
		}
	})
}

// Nobody reads what it writes from then on, so an error tells it to stop.
func TestAHandlerCannotWriteOnceItsScrapeIsOver(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var before, after error
		a, _ := serving(t, func(w http.ResponseWriter, _ *http.Request) {
			_, before = io.WriteString(w, "up 1\n")
			time.Sleep(20 * time.Second) // Ignores its context
			_, after = io.WriteString(w, "up 1\n")
		})
		a.scrape(t.Context(), scrapeOf("metrics"), time.Now())
		time.Sleep(time.Minute)
		synctest.Wait()
		if before != nil || !errors.Is(after, context.DeadlineExceeded) {
			t.Errorf("writes returned %v, then %v", before, after)
		}
	})
}

func TestAScrapeThatWaitedOutItsTimeoutIsNotRun(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		called := false
		a, _ := serving(t, func(http.ResponseWriter, *http.Request) { called = true })
		arrived := time.Now()
		time.Sleep(15 * time.Second)
		if r := a.scrape(t.Context(), scrapeOf("metrics"), arrived); r.status != http.StatusRequestTimeout || called {
			t.Errorf("got %d, called: %t", r.status, called)
		}
	})
}
