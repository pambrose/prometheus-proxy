package agent

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"runtime/debug"
	"strconv"
	"strings"
	"sync/atomic"
	"time"

	"github.com/pambrose/prometheus-proxy/go/internal/pb"
)

// The most a handler may write, which is what a proxy at its defaults takes.
const maxBodySize = 10 * 1024 * 1024

// How long a handler whose scrape has timed out may take to return before its path counts as stuck.
const handlerStopTime = 100 * time.Millisecond

// What the proxy shows as a path's target, as it does for the JVM agent's in-process metrics.
const inProcess = "in-process"

var (
	errBodyTooLarge = fmt.Errorf("the body is over %d bytes", maxBodySize)
	errHandlerEnded = errors.New("the path's handler panicked, or ended its goroutine")
	errHandlerStuck = errors.New("a call to the path's handler that outlasted its scrape hasn't returned")
)

// servedPath is a path the agent serves, as the proxy knows it.
type servedPath struct {
	name    string
	handler http.Handler
	labels  string
	// How many calls to the handler outlasted their scrapes and haven't returned. While there are any it isn't called,
	// or each scrape would leave another behind.
	stuck atomic.Int32
	// How large the last scrape's body was, which the next one's is likely to be
	lastSize atomic.Int64

	// Whether the proxy gave the path to another agent, or refused it to this one and then said it's free, and the agent
	// that has it, "" for none or one not known. It outlasts the connection, whose mu guards it, so the next one doesn't
	// take the path from an agent that serves it.
	lost   bool
	holder string
}

// scrape runs the scrape the proxy sent in request, which the agent got at arrived, and returns what to answer.
func (a *Agent) scrape(ctx context.Context, request *pb.ScrapeRequest, arrived time.Time) *result {
	var r *result
	if path := a.servedPath(request.GetPath()); path != nil {
		r = a.runScrape(ctx, path, request, arrived)
	} else {
		r = failure(http.StatusNotFound, "the agent has no such path")
	}
	if request.GetDebugEnabled() {
		r.url = inProcess
	}
	// One the connection's end stopped is answered to nobody
	if !r.succeeded() && ctx.Err() == nil {
		a.config.Logger.Warn("A scrape failed", "path", shown(request.GetPath()), "status", r.status, "reason", r.reason)
	}
	return r
}

func (a *Agent) servedPath(name string) *servedPath {
	for _, path := range a.paths {
		if path.name == name {
			return path
		}
	}
	return nil
}

func (a *Agent) runScrape(
	ctx context.Context, path *servedPath, request *pb.ScrapeRequest, arrived time.Time,
) *result {
	timeout := a.config.ScrapeTimeout
	// Compared in milliseconds, since a Duration can't hold every number of them
	if millis := request.GetScrapeTimeoutMillis(); millis > 0 && millis < timeout.Milliseconds() {
		timeout = time.Duration(millis) * time.Millisecond
	}
	ctx, cancel := context.WithDeadline(ctx, arrived.Add(timeout))
	defer cancel()

	answer := &answerWriter{ctx: ctx, header: http.Header{}}
	lastSize := int(path.lastSize.Load())
	answer.body.Grow(lastSize + lastSize/8)
	err := path.call(answer, handlerRequest(ctx, path, request, timeout), a.config.Logger)
	switch {
	// First, as a handler left behind may still be writing its answer
	case ctx.Err() != nil:
		return failure(http.StatusRequestTimeout, fmt.Sprintf("the scrape took longer than %v", timeout))
	case answer.tooLarge:
		return failure(http.StatusRequestEntityTooLarge, errBodyTooLarge.Error())
	case err != nil:
		return failure(http.StatusServiceUnavailable, err.Error())
	}
	path.lastSize.Store(int64(answer.body.Len()))
	answer.WriteHeader(http.StatusOK)
	return newResult(answer.status, answer.contentType, answer.body.Bytes())
}

// handlerRequest returns what a handler is asked, as the target of a scrape is.
func handlerRequest(
	ctx context.Context, path *servedPath, request *pb.ScrapeRequest, timeout time.Duration,
) *http.Request {
	accept := request.GetAccept()
	if !request.GetProtobuf() {
		accept = textOnlyAccept(accept)
	}
	header := http.Header{}
	header.Set("X-Prometheus-Scrape-Timeout-Seconds", strconv.FormatFloat(timeout.Seconds(), 'f', -1, 64))
	for name, value := range map[string]string{"Accept": accept, "Authorization": request.GetAuthHeader()} {
		if value != "" {
			header.Set(name, value)
		}
	}
	target := &url.URL{Path: "/" + path.name, RawQuery: request.GetEncodedQueryParams()}
	r := &http.Request{
		Method:     http.MethodGet,
		URL:        target,
		RequestURI: target.RequestURI(),
		Proto:      "HTTP/1.1",
		ProtoMajor: 1,
		ProtoMinor: 1,
		Host:       "localhost",
		Header:     header,
		Body:       http.NoBody,
	}
	return r.WithContext(ctx)
}

// call has the path's handler answer r on w, and returns once it has or, leaving it behind, once r's context is done,
// and a timed-out handler has had handlerStopTime to return.
func (p *servedPath) call(w http.ResponseWriter, r *http.Request, log *slog.Logger) error {
	if err := r.Context().Err(); err != nil {
		return err
	}
	if p.stuck.Load() > 0 {
		return errHandlerStuck
	}
	ended := make(chan error, 1)
	go func() {
		// Stays so for a handler that panics, or ends its goroutine
		err := errHandlerEnded
		defer func() {
			if cause := recover(); cause != nil {
				log.Error("A path's handler panicked", "path", p.name, "panic", cause, "stack", string(debug.Stack()))
			}
			ended <- err
		}()
		p.handler.ServeHTTP(w, r)
		err = nil
	}()
	select {
	case err := <-ended:
		return err
	case <-r.Context().Done():
		p.leave(ended, r.Context().Err())
		return r.Context().Err()
	}
}

// leave stops waiting for a call to the handler, its scrape over for cause, and counts it as stuck until it has ended.
// One whose scrape timed out gets handlerStopTime first, since the next scrape waiting may be of this path, and a
// handler that stops as its scrape does isn't stuck. At the connection's end nothing waits.
func (p *servedPath) leave(ended <-chan error, cause error) {
	if errors.Is(cause, context.DeadlineExceeded) {
		select {
		case <-ended:
			return
		case <-time.After(handlerStopTime):
		}
	}
	p.stuck.Add(1)
	go func() {
		<-ended
		p.stuck.Add(-1)
	}()
}

// answerWriter is the http.ResponseWriter that keeps a handler's answer to a scrape.
type answerWriter struct {
	ctx         context.Context
	header      http.Header
	status      int
	contentType string
	body        bytes.Buffer
	tooLarge    bool
}

func (w *answerWriter) Header() http.Header { return w.header }

// WriteHeader takes the first status that isn't informational, and the content type as it is then, as net/http does.
func (w *answerWriter) WriteHeader(status int) {
	informational := status >= 100 && status <= 199
	if w.status == 0 && !informational {
		w.status = status
		w.contentType = w.header.Get("Content-Type")
	}
}

func (w *answerWriter) Write(data []byte) (int, error) {
	w.WriteHeader(http.StatusOK)
	if err := w.ctx.Err(); err != nil {
		return 0, err
	}
	if w.tooLarge || w.body.Len()+len(data) > maxBodySize {
		w.tooLarge = true
		return 0, errBodyTooLarge
	}
	return w.body.Write(data)
}

// Flush does nothing, since the answer goes whole: a handler may expect any http.ResponseWriter to have it.
func (w *answerWriter) Flush() {}

// textOnlyAccept returns the entries of accept, a scrape's Accept header, that a handler answers in text, for a scrape
// whose body has to be: those for the text formats, and for any type. Any client writes the header, so the ones to keep
// are named, not protobuf's to drop; and one that names protobuf in a parameter goes too, since some libraries look for
// it anywhere in the header.
func textOnlyAccept(accept string) string {
	var kept []string
	for entry := range strings.SplitSeq(accept, ",") {
		entry = strings.TrimSpace(entry)
		switch mediaType(entry) {
		case "text/plain", "application/openmetrics-text", "*/*":
			if !strings.Contains(strings.ToLower(entry), "protobuf") {
				kept = append(kept, entry)
			}
		}
	}
	return strings.Join(kept, ",")
}

// mediaType returns the type and subtype of a content type, or of an entry of an Accept header, in lower case.
func mediaType(contentType string) string {
	name, _, _ := strings.Cut(contentType, ";")
	return strings.ToLower(strings.TrimSpace(name))
}

// The most of a string from the proxy that goes in a log line.
const maxShown = 256

// shown returns text, which came from the proxy, cut to what a log line needs. slog escapes it.
func shown(text string) string {
	if len(text) <= maxShown {
		return text
	}
	return strings.ToValidUTF8(text[:maxShown], "") + "..."
}
