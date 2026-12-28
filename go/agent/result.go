package agent

import (
	"bytes"
	"compress/gzip"
	"fmt"
	"hash/crc32"
	"net/http"
	"slices"
	"strings"
	"sync"
	"unicode/utf8"

	"google.golang.org/protobuf/proto"

	"github.com/pambrose/prometheus-proxy/go/internal/pb"
)

const (
	// The largest text body that goes as it is; gzip saves little on a smaller one.
	maxPlainSize = 512
	// The gzipped size from which a body goes in chunks, and the most of it a chunk holds.
	chunkSize = 32 * 1024
	// The content type of a handler that names none.
	defaultContentType = "text/plain; version=0.0.4; charset=utf-8"
	protobufMediaType  = "application/vnd.google.protobuf"
)

// result is how a scrape went: the body its handler wrote, as it goes to the proxy, or why there is none.
type result struct {
	status      int
	contentType string
	reason      string
	// What the handler wrote with an error, for the agent's log alone: its words may not be the proxy's to know
	cause  string
	url    string
	text   string
	zipped []byte
}

// newResult returns the result of a scrape whose handler answered. The proxy takes no body with an error.
func newResult(status int, contentType string, body []byte) *result {
	if status < 200 || status > 299 {
		r := failure(status, fmt.Sprintf("the path's handler answered %d %s", status, http.StatusText(status)))
		r.cause = cut(string(bytes.TrimSpace(body)), maxCause)
		return r
	}
	if strings.TrimSpace(contentType) == "" {
		contentType = defaultContentType
	}
	// Any bytes can be in a header, but a message with a string that isn't UTF-8 can't be sent, and ends its stream
	r := &result{status: status, contentType: strings.ToValidUTF8(contentType, "?")}
	if len(body) <= maxPlainSize && fitsString(contentType, body) {
		r.text = string(body)
	} else {
		r.zipped = zip(body)
	}
	return r
}

// fitsString says whether a body can go in a message's string, the plain form, which can't hold protobuf's bytes, nor
// text in another encoding.
func fitsString(contentType string, body []byte) bool {
	return mediaType(contentType) != protobufMediaType && utf8.Valid(body)
}

// failure returns the result of a scrape that got no body. The proxy logs reason, and shows it on its dashboard.
func failure(status int, reason string) *result {
	return &result{status: status, reason: reason}
}

// A gzip.Writer takes about a megabyte, so scrapes at once, or soon after one another, share them.
var zippers = sync.Pool{New: func() any { return gzip.NewWriter(nil) }}

func zip(body []byte) []byte {
	var zipped bytes.Buffer
	writer := zippers.Get().(*gzip.Writer)
	writer.Reset(&zipped)
	// Neither call fails: a Buffer takes every write
	_, _ = writer.Write(body)
	_ = writer.Close()
	writer.Reset(nil) // Or it would keep zipped for as long as it's in the pool
	zippers.Put(writer)
	return zipped.Bytes()
}

func (r *result) succeeded() bool { return r.reason == "" }

// isChunked says whether the result goes in chunks, not in one message.
func (r *result) isChunked() bool { return len(r.zipped) >= chunkSize }

// messages returns the messages that carry the result to the proxy, in order.
func (r *result) messages(agentID string, scrapeID int64) []proto.Message {
	if r.isChunked() {
		return r.chunks(agentID, scrapeID)
	}
	return []proto.Message{r.response(agentID, scrapeID)}
}

// response returns the message that carries the whole result.
func (r *result) response(agentID string, scrapeID int64) *pb.ScrapeResponse {
	response := &pb.ScrapeResponse{
		ValidResponse: r.succeeded(),
		AgentId:       agentID,
		ScrapeId:      scrapeID,
		StatusCode:    int32(r.status),
		FailureReason: r.reason,
		Url:           r.url,
		ContentType:   r.contentType,
	}
	if r.zipped != nil {
		response.Zipped = true
		response.ContentOneOf = &pb.ScrapeResponse_ContentAsZipped{ContentAsZipped: r.zipped}
	} else {
		response.ContentOneOf = &pb.ScrapeResponse_ContentAsText{ContentAsText: r.text}
	}
	return response
}

// chunks returns the messages that carry the result in parts: a header, the gzipped bytes, and a summary. Each part has
// the checksum of every byte so far, not of the part alone.
func (r *result) chunks(agentID string, scrapeID int64) []proto.Message {
	header := &pb.HeaderData{
		HeaderValidResponse: true, // A failure has no body to send in chunks
		HeaderAgentId:       agentID,
		HeaderScrapeId:      scrapeID,
		HeaderStatusCode:    int32(r.status),
		HeaderUrl:           r.url,
		HeaderContentType:   r.contentType,
		HeaderZipped:        true,
	}
	messages := []proto.Message{&pb.ChunkedScrapeResponse{ChunkOneOf: &pb.ChunkedScrapeResponse_Header{Header: header}}}
	count, checksum := 0, uint32(0)
	for part := range slices.Chunk(r.zipped, chunkSize) {
		count++
		checksum = crc32.Update(checksum, crc32.IEEETable, part)
		chunk := &pb.ChunkData{
			ChunkScrapeId:  scrapeID,
			ChunkCount:     int32(count),
			ChunkByteCount: int32(len(part)),
			ChunkChecksum:  int64(checksum),
			ChunkBytes:     part,
		}
		messages = append(messages, &pb.ChunkedScrapeResponse{ChunkOneOf: &pb.ChunkedScrapeResponse_Chunk{Chunk: chunk}})
	}
	summary := &pb.SummaryData{
		SummaryScrapeId:   scrapeID,
		SummaryChunkCount: int32(count),
		SummaryByteCount:  int32(len(r.zipped)),
		SummaryChecksum:   int64(checksum),
	}
	return append(messages, &pb.ChunkedScrapeResponse{ChunkOneOf: &pb.ChunkedScrapeResponse_Summary{Summary: summary}})
}
