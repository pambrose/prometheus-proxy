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
	"unicode/utf8"

	"github.com/pambrose/prometheus-proxy/go/internal/pb"
)

// The most a handler may write, which is what a proxy at its defaults takes.
const maxBodySize = 10 * 1024 * 1024

// How long a handler whose scrape has timed out may take to return before its path counts as stuck.
const handlerStopTime = 100 * time.Millisecond

// The header that tells a handler how many seconds it has.
const timeoutHeader = "X-Prometheus-Scrape-Timeout-Seconds"

// What the proxy shows as a path's target, as it does for the JVM agent's in-process metrics.
const inProcess = "in-process"

var (
	errBodyTooLarge   = fmt.Errorf("the body is over %d bytes", maxBodySize)
	errHandlerAborted = errors.New("the path's handler cut its answer short")
	errHandlerEnded   = errors.New("the path's handler panicked, or ended its goroutine")
	errHandlerStuck   = errors.New("a call to the path's handler that outlasted its scrape hasn't returned")
)

// The server in a handler's context, as net/http's puts itself there, which serves nothing. An httputil.ReverseProxy
// that finds none takes it that nobody would recover its panic, and returns as if its target's answer were whole.
var handlerServer = &http.Server{}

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

	// The proxies, by their endpoints, that gave the path to another agent, or refused it to this one and then said it's
	// free, each until it gives this agent the path. With each is the agent that has the path there, "" for none or one
	// not known. While there are any, every proxy is asked for the path only if no other agent serves it, since what one
	// says of a path says nothing of another. They outlast the connection, whose mu guards them.
	lostAt map[string]string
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
		a.config.Logger.Warn("A scrape failed",
			"path", shown(request.GetPath()), "status", r.status, "reason", r.reason, "cause", r.cause)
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
	err := path.call(answer, handlerRequest(ctx, path, request), a.config.Logger)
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
	return answer.result()
}

// handlerRequest returns what a handler is asked, as the target of a scrape is, by ctx's deadline.
func handlerRequest(ctx context.Context, path *servedPath, request *pb.ScrapeRequest) *http.Request {
	accept := request.GetAccept()
	if !request.GetProtobuf() {
		accept = textOnlyAccept(accept)
	}
	header := http.Header{}
	// Not the scrape's whole timeout, part of which may have gone on waiting for its turn
	deadline, _ := ctx.Deadline()
	header.Set(timeoutHeader, strconv.FormatFloat(time.Until(deadline).Seconds(), 'f', -1, 64))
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
	return r.WithContext(context.WithValue(ctx, http.ServerContextKey, handlerServer))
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
			switch cause := recover(); cause {
			case nil:
			case http.ErrAbortHandler: // How a handler ends an answer it can't finish, which net/http doesn't log either
				err = errHandlerAborted
			default:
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
	length      string // Its Content-Length, as the handler set it
	encoding    string // And its Content-Encoding
	body        bytes.Buffer
	tooLarge    bool
}

func (w *answerWriter) Header() http.Header { return w.header }

// WriteHeader takes the first status that isn't informational, and the content's headers as they are then, as net/http
// does.
func (w *answerWriter) WriteHeader(status int) {
	informational := status >= 100 && status <= 199
	if w.status == 0 && !informational {
		w.status = status
		w.contentType = w.header.Get("Content-Type")
		w.length = w.header.Get("Content-Length")
		w.encoding = w.header.Get("Content-Encoding")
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

// result returns the result of a scrape whose handler has returned.
func (w *answerWriter) result() *result {
	w.WriteHeader(http.StatusOK)
	if w.status < 200 || w.status > 299 {
		r := failure(w.status, fmt.Sprintf("the path's handler answered %d %s", w.status, http.StatusText(w.status)))
		r.cause = cut(string(bytes.TrimSpace(w.body.Bytes())), maxCause)
		return r
	}
	if !w.isWhole() {
		return failure(http.StatusServiceUnavailable, fmt.Sprintf(
			"the path's handler wrote %d bytes, where its Content-Length is %s", w.body.Len(), w.length))
	}
	if w.isEncoded() {
		return failure(http.StatusServiceUnavailable, fmt.Sprintf(
			"the path's handler answered in the encoding %q, where the agent takes an answer as it is", shown(w.encoding)))
	}
	return newResult(w.status, w.contentType, w.body.Bytes())
}

// isWhole says whether the body is as long as its Content-Length, if it has one that's a length. A handler that relays
// an answer may have got only the start of it, which Prometheus could read as the whole.
func (w *answerWriter) isWhole() bool {
	length, err := strconv.ParseUint(w.length, 10, 64)
	return err != nil || length == uint64(w.body.Len())
}

// isEncoded says whether the body is in the encoding its Content-Encoding names, though the scrape asked for none:
// passed on, it would reach Prometheus as metrics it can't read. The header alone doesn't tell, since plain text can be
// marked with one by mistake, its charset for one, and Prometheus reads that. So the body has to begin as gzip does,
// or, unless it's protobuf, be neither UTF-8 nor free of the control characters no text in another charset has.
func (w *answerWriter) isEncoded() bool {
	if w.encoding == "" || strings.EqualFold(w.encoding, "identity") {
		return false
	}
	body := w.body.Bytes()
	return bytes.HasPrefix(body, []byte{0x1f, 0x8b}) ||
		mediaType(w.contentType) != protobufMediaType && !utf8.Valid(body) && bytes.ContainsFunc(body, isControl)
}

func isControl(r rune) bool { return r < ' ' && r != '\t' && r != '\n' && r != '\r' }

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

// The most of why something failed that goes in a log line. A metrics library's error names the metric at fault, with
// its labels, and one for a certificate ends with the name it isn't for, after some 200 characters of gRPC's.
const maxCause = 1024

// shown returns text, which came from the proxy, cut to what a log line needs. slog escapes it.
func shown(text string) string { return cut(text, maxShown) }

// cut returns text, or its first most bytes and "..." for a longer one.
func cut(text string, most int) string {
	if len(text) <= most {
		return text
	}
	return strings.ToValidUTF8(text[:most], "") + "..."
}
