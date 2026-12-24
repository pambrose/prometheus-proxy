package agent

import (
	"bytes"
	"compress/gzip"
	"hash/crc32"
	"io"
	"math/rand/v2"
	"strings"
	"testing"

	"google.golang.org/protobuf/proto"

	"github.com/pambrose/prometheus-proxy/go/internal/pb"
)

const (
	textFormat     = "text/plain; version=0.0.4; charset=utf-8"
	protobufFormat = "application/vnd.google.protobuf; proto=io.prometheus.client.MetricFamily; encoding=delimited"
)

func unzipped(t *testing.T, zipped []byte) []byte {
	t.Helper()
	reader, err := gzip.NewReader(bytes.NewReader(zipped))
	if err != nil {
		t.Fatal(err)
	}
	body, err := io.ReadAll(reader)
	if err != nil {
		t.Fatal(err)
	}
	return body
}

// Bytes gzip can't make smaller
func randomBytes(size int) []byte {
	random := rand.New(rand.NewPCG(1, 2))
	body := make([]byte, size)
	for i := range body {
		body[i] = byte(random.UintN(256))
	}
	return body
}

func TestSmallTextGoesAsText(t *testing.T) {
	for _, body := range []string{"", "up 1\n", strings.Repeat("é", 256)} {
		response := newResult(200, textFormat, []byte(body)).response("7", 42)
		if response.GetZipped() || response.GetContentAsText() != body {
			t.Errorf("a body of %d bytes: got %v", len(body), response)
		}
		if response.GetAgentId() != "7" || response.GetScrapeId() != 42 || response.GetStatusCode() != 200 ||
			!response.GetValidResponse() || response.GetContentType() != textFormat {
			t.Errorf("got %v", response)
		}
	}
}

func TestOtherBodiesGoGzipped(t *testing.T) {
	for name, c := range map[string]struct {
		contentType string
		body        []byte
	}{
		"text over 512 bytes": {textFormat, []byte(strings.Repeat("x", 513))},
		"a little protobuf":   {protobufFormat, []byte{3, 10, 1, 97}},
		"no protobuf at all":  {protobufFormat, nil},
		// A protobuf string can't hold it, and the stream would end with the message that failed
		"text that isn't UTF-8": {textFormat, []byte("up{city=\"Z\xfcrich\"} 1\n")},
	} {
		t.Run(name, func(t *testing.T) {
			response := newResult(200, c.contentType, c.body).response("7", 42)
			if !response.GetZipped() || response.GetContentType() != c.contentType {
				t.Fatalf("got %v", response)
			}
			if got := unzipped(t, response.GetContentAsZipped()); !bytes.Equal(got, c.body) {
				t.Errorf("got %q, want %q", got, c.body)
			}
			if _, err := proto.Marshal(response); err != nil {
				t.Error(err)
			}
		})
	}
}

func TestOnlyABodyThatIsLargeGzippedGoesInChunks(t *testing.T) {
	if newResult(200, textFormat, []byte(strings.Repeat("x", 1_000_000))).isChunked() {
		t.Error("a body that gzips to almost nothing goes in chunks")
	}
	if !newResult(200, textFormat, randomBytes(chunkSize+1)).isChunked() {
		t.Error("a body over a chunk's size once gzipped goes whole")
	}
}

func TestChunks(t *testing.T) {
	body := randomBytes(3*chunkSize + 1000)
	r := newResult(200, textFormat, body)
	var messages []*pb.ChunkedScrapeResponse
	for message := range r.chunks("7", 42) {
		messages = append(messages, message)
	}

	header := messages[0].GetHeader()
	if header.GetHeaderAgentId() != "7" || header.GetHeaderScrapeId() != 42 || header.GetHeaderStatusCode() != 200 ||
		!header.GetHeaderValidResponse() || !header.GetHeaderZipped() || header.GetHeaderContentType() != textFormat {
		t.Errorf("got the header %v", header)
	}
	var sent []byte
	parts := messages[1 : len(messages)-1]
	if len(parts) != 4 {
		t.Errorf("got %d chunks, want 4", len(parts))
	}
	for i, message := range parts {
		chunk := message.GetChunk()
		sent = append(sent, chunk.GetChunkBytes()...)
		if chunk.GetChunkScrapeId() != 42 || int(chunk.GetChunkCount()) != i+1 ||
			int(chunk.GetChunkByteCount()) != len(chunk.GetChunkBytes()) || len(chunk.GetChunkBytes()) > chunkSize {
			t.Errorf("chunk %d: got scrape %d, count %d, and %d bytes of %d", i+1, chunk.GetChunkScrapeId(),
				chunk.GetChunkCount(), chunk.GetChunkByteCount(), len(chunk.GetChunkBytes()))
		}
		if want := int64(crc32.ChecksumIEEE(sent)); chunk.GetChunkChecksum() != want {
			t.Errorf("chunk %d: got the checksum %d, want %d, of every byte so far", i+1, chunk.GetChunkChecksum(), want)
		}
	}
	summary := messages[len(messages)-1].GetSummary()
	if summary.GetSummaryScrapeId() != 42 || int(summary.GetSummaryChunkCount()) != len(parts) ||
		int(summary.GetSummaryByteCount()) != len(sent) || summary.GetSummaryChecksum() != int64(crc32.ChecksumIEEE(sent)) {
		t.Errorf("got the summary %v", summary)
	}
	if !bytes.Equal(unzipped(t, sent), body) {
		t.Error("the chunks don't make the body")
	}
}

func TestAFailureHasNoBody(t *testing.T) {
	for name, r := range map[string]*result{
		"the handler's error": newResult(500, textFormat, []byte("stack trace")),
		"the agent's":         failure(408, "too slow"),
	} {
		response := r.response("7", 42)
		if response.GetValidResponse() || response.GetZipped() || response.GetContentAsText() != "" {
			t.Errorf("%s: got %v", name, response)
		}
		if response.GetFailureReason() == "" {
			t.Errorf("%s: got no reason", name)
		}
	}
}

// A handler's header is any bytes, but a protobuf string that isn't UTF-8 fails its message, which ends the stream.
func TestAContentTypeThatIsNotUTF8StillGoes(t *testing.T) {
	response := newResult(200, "text/plain; a=\xff", nil).response("7", 42)
	if _, err := proto.Marshal(response); err != nil {
		t.Error(err)
	}
}
