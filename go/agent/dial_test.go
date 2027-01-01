package agent

import (
	"bytes"
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"slices"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"
)

// fakeHTTPProxy is an HTTP proxy that keeps each request for a tunnel, then answers it as a test says.
type fakeHTTPProxy struct {
	address  string
	requests chan *http.Request
}

func startHTTPProxy(t *testing.T, answer func(client net.Conn)) *fakeHTTPProxy {
	t.Helper()
	requests := make(chan *http.Request, 10)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, request *http.Request) {
		client, _, err := http.NewResponseController(w).Hijack()
		if err != nil {
			t.Error(err)
			return
		}
		t.Cleanup(func() { _ = client.Close() })
		requests <- request
		answer(client)
	}))
	t.Cleanup(server.Close)
	return &fakeHTTPProxy{address: server.Listener.Addr().String(), requests: requests}
}

func answering(answer string) func(net.Conn) {
	return func(client net.Conn) { _, _ = io.WriteString(client, answer) }
}

// gRPC sent it one's login, in the clear, to a port that expects TLS.
func TestALoginIsNotSentToAnHTTPProxyTheAgentCannotUse(t *testing.T) {
	httpProxy := startHTTPProxy(t, answering("HTTP/1.1 200 OK\r\n\r\n"))
	t.Setenv("HTTPS_PROXY", "https://user:secret@"+httpProxy.address)
	config := validConfig()
	config.Proxies = []string{"0.0.0.0:1"} // Refused at once, with no name to look up
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	if _, err := newAgent(t, config).connect(ctx); err == nil || strings.Contains(err.Error(), "secret") {
		t.Errorf("connecting gave %v", err)
	}
	if sent := len(httpProxy.requests); sent != 0 {
		t.Errorf("the agent sent the HTTP proxy %d requests", sent)
	}
}

// networkWith returns the network of an agent that connects to endpoint, with these variables, and what it logged.
func networkWith(variables map[string]string, endpoint string) (network, string) {
	var logged bytes.Buffer
	getenv := func(name string) string { return variables[name] }
	n := networkFrom(getenv, []string{endpoint}, slog.New(slog.NewTextHandler(&logged, nil)))
	return n, logged.String()
}

// isProxied says whether the agent goes to an endpoint through an HTTP proxy.
func (n network) isProxied(endpoint string) bool {
	target, _ := n.route(endpoint)
	return strings.HasPrefix(target, "passthrough:")
}

func TestNoProxyIsReadAsTheTableSays(t *testing.T) {
	table, err := os.ReadFile("testdata/no_proxy.txt")
	if err != nil {
		t.Fatal(err)
	}
	unescape := strings.NewReplacer(`\n`, "\n", `\r`, "\r").Replace
	rows := 0
	for row := range strings.Lines(string(table)) {
		row = strings.TrimSpace(row)
		if row == "" || strings.HasPrefix(row, "#") {
			continue
		}
		rows++
		columns := strings.Split(row, "|")
		if len(columns) != 3 {
			t.Fatalf("not a row: %s", row)
		}
		for i := range columns {
			columns[i] = strings.TrimSpace(columns[i])
		}
		noProxy, host, want := unescape(columns[0]), columns[1], columns[2]
		got := "proxied"
		if parseNoProxy(noProxy).covers(net.JoinHostPort(host, "50051")) {
			got = "direct"
		}
		if got != want {
			t.Errorf("%s: got %s", row, got)
		}
	}
	if rows == 0 {
		t.Error("the table has no rows")
	}
}

func TestHTTPSProxyNamesTheWayOut(t *testing.T) {
	const endpoint = "proxy.example.com:50051"
	for name, c := range map[string]struct {
		variables map[string]string
		want      string // The HTTP proxy's address, or "" for none
	}{
		"unset":                    {nil, ""},
		"blank":                    {map[string]string{"HTTPS_PROXY": " "}, ""},
		"capitals":                 {map[string]string{"HTTPS_PROXY": "http://squid:3128"}, "squid:3128"},
		"small letters":            {map[string]string{"https_proxy": "http://squid:3128"}, "squid:3128"},
		"capitals first":           {map[string]string{"HTTPS_PROXY": "http://a:1", "https_proxy": "http://b:2"}, "a:1"},
		"blank capitals":           {map[string]string{"HTTPS_PROXY": "", "https_proxy": "http://b:2"}, "b:2"},
		"no port":                  {map[string]string{"HTTPS_PROXY": "http://squid"}, "squid:80"},
		"no scheme or port":        {map[string]string{"HTTPS_PROXY": "squid"}, "squid:80"},
		"a login":                  {map[string]string{"HTTPS_PROXY": "HTTP://user:p%40ss@squid:3128/"}, "squid:3128"},
		"an @ in the password":     {map[string]string{"HTTPS_PROXY": "http://user:p@ss@squid:3128"}, "squid:3128"},
		"an IPv6 address":          {map[string]string{"HTTPS_PROXY": "http://[fd00::1]"}, "[fd00::1]:80"},
		"another variable":         {map[string]string{"HTTP_PROXY": "http://squid:3128"}, ""},
		"covered in small letters": {map[string]string{"HTTPS_PROXY": "http://squid", "no_proxy": "example.com"}, ""},
	} {
		n, logged := networkWith(c.variables, endpoint)
		if got := n.isProxied(endpoint); got != (c.want != "") || got && n.httpProxy.address != c.want {
			t.Errorf("%s: got %t, %+v, want %q", name, got, n.httpProxy, c.want)
		}
		if logged != "" {
			t.Errorf("%s: got the log %q", name, logged)
		}
	}
}

// It's set for a whole machine, perhaps for other programs, so the agent goes on without it.
func TestAnHTTPSProxyTheAgentCannotUseIsIgnoredWithAWarning(t *testing.T) {
	const endpoint = "proxy.example.com:50051"
	for _, value := range []string{
		"https://user:secret@squid:3128",
		"socks5://squid",
		"http://",
		"http://squid:port",
		"http://squid:0",
		"http://squid/secret",
		"http://squid#secret:3128",
		"http://squid?secret:3128",
		"http://us%3Aer:secret@squid",
		"http://user:%secret@squid",
		"secret with spaces",
		// With its host left out
		"http://user:secret",
		"http://user:secret:3128",
		"user:secret:3128",
	} {
		variables := map[string]string{"https_proxy": value}
		n, logged := networkWith(variables, endpoint)
		if n.isProxied(endpoint) {
			t.Errorf("%s: the agent goes through it", value)
		}
		if strings.Count(logged, "level=WARN") != 1 || !strings.Contains(logged, "variable=https_proxy") {
			t.Errorf("%s: got the log %q, want one warning that names the variable", value, logged)
		}
		if strings.Contains(logged, "secret") {
			t.Errorf("%s: the log has the password: %s", value, logged)
		}
		// An endpoint no HTTP proxy is used for makes it no news
		if _, logged := networkWith(variables, "localhost:50051"); logged != "" {
			t.Errorf("%s: got the log %q", value, logged)
		}
	}
}

// dialThrough has the agent dial an endpoint only the HTTP proxy could look up, through the one at url.
func dialThrough(ctx context.Context, t *testing.T, url string) (net.Conn, error) {
	t.Helper()
	httpProxy, err := parseHTTPProxy(url)
	if err != nil {
		t.Fatal(err)
	}
	return httpProxy.dial(ctx, "proxy.invalid:50051")
}

func TestTheAgentTunnelsThroughTheHTTPProxy(t *testing.T) {
	// What the agent's proxy says at once comes right behind the HTTP proxy's answer, and more of it later
	httpProxy := startHTTPProxy(t, func(client net.Conn) {
		_, _ = io.WriteString(client, "HTTP/1.1 200 Connection established\r\n\r\ntunneled")
		_, _ = io.Copy(client, client)
	})
	conn, err := dialThrough(t.Context(), t, "http://user:p%40ss:word@"+httpProxy.address)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = conn.Close() }()
	_ = conn.SetDeadline(time.Now().Add(10 * time.Second))

	request := <-httpProxy.requests
	asked := request.Method + " " + request.RequestURI + ", Host " + request.Host
	if want := "CONNECT proxy.invalid:50051, Host proxy.invalid:50051"; asked != want {
		t.Errorf("got %s, want %s", asked, want)
	}
	want := "Basic " + base64.StdEncoding.EncodeToString([]byte("user:p@ss:word"))
	if got := request.Header.Get("Proxy-Authorization"); got != want {
		t.Errorf("got the login %q, want %q", got, want)
	}
	_, _ = io.WriteString(conn, ", and echoed")
	const said = "tunneled, and echoed"
	got := make([]byte, len(said))
	if _, err := io.ReadFull(conn, got); err != nil || string(got) != said {
		t.Errorf("read %q, %v, want %q", got, err, said)
	}
}

func TestATunnelTheHTTPProxyDoesNotOpen(t *testing.T) {
	for name, c := range map[string]struct{ answer, want string }{
		"refused":  {"HTTP/1.1 407 Proxy Authentication Required\r\n\r\n", `it answered "407 Proxy Authentication Required"`},
		"endless":  {"HTTP/1.1 200 OK\r\nX: " + strings.Repeat("x", 1_000_000), "its answer is too long"},
		"not HTTP": {"SSH-2.0-OpenSSH_10.2\r\n\r\n", "its answer: malformed HTTP response"},
	} {
		t.Run(name, func(t *testing.T) {
			httpProxy := startHTTPProxy(t, answering(c.answer))
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			defer cancel()
			_, err := dialThrough(ctx, t, "http://user:secret@"+httpProxy.address)
			if err == nil {
				t.Fatal("it connected")
			}
			want := "through the HTTP proxy " + httpProxy.address + ": " + c.want
			if got := err.Error(); !strings.HasPrefix(got, want) || strings.Contains(got, "secret") {
				t.Errorf("got %q, want %q", got, want)
			}
		})
	}
}

// twoAddresses starts an HTTP proxy at each of two addresses of the name it returns, with a port. The one the agent
// connects to first answers as first says, and the other as second does. asked gives the address of each one asked for
// a tunnel, in order.
func twoAddresses(t *testing.T, first, second func(client net.Conn)) (address string, asked func() []string) {
	t.Helper()
	one, two := listenAtTwoAddresses(t)
	var mu sync.Mutex
	var seen []string
	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		client, _, err := http.NewResponseController(w).Hijack()
		if err != nil {
			t.Error(err)
			return
		}
		t.Cleanup(func() { _ = client.Close() })
		mu.Lock()
		seen = append(seen, client.LocalAddr().String())
		answer := second
		if client.LocalAddr().String() == seen[0] {
			answer = first
		}
		mu.Unlock()
		answer(client)
	})
	addresses := []netip.Addr{}
	for _, listener := range []net.Listener{one, two} {
		server := httptest.NewUnstartedServer(handler)
		_ = server.Listener.Close()
		server.Listener = listener
		server.Start()
		t.Cleanup(server.Close)
		addresses = append(addresses, listener.Addr().(*net.TCPAddr).AddrPort().Addr().Unmap())
	}
	fakeDNS(t, map[string][]netip.Addr{"squid.test.": addresses})
	port := one.Addr().(*net.TCPAddr).Port
	return fmt.Sprintf("squid.test:%d", port), func() []string {
		mu.Lock()
		defer mu.Unlock()
		return slices.Clone(seen)
	}
}

// listenAtTwoAddresses listens on one port of two of this machine's own addresses. Linux has all of 127.0.0.0/8, and
// macOS only the first of it.
func listenAtTwoAddresses(t *testing.T) (one, two net.Listener) {
	t.Helper()
	one, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	_, port, _ := net.SplitHostPort(one.Addr().String())
	for _, host := range []string{"127.0.0.2", "::1"} {
		if two, err := net.Listen("tcp", net.JoinHostPort(host, port)); err == nil {
			return one, two
		}
	}
	_ = one.Close()
	t.Skip("this machine has one loopback address")
	return nil, nil
}

func silent(client net.Conn) { _, _ = io.Copy(io.Discard, client) }

// dialInTime is dialThrough for a connection that comes before ctx is done, not as it ends.
func dialInTime(ctx context.Context, t *testing.T, url string) net.Conn {
	t.Helper()
	conn, err := dialThrough(ctx, t, url)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	if ctx.Err() != nil {
		t.Error("it took all the time there was")
	}
	return conn
}

// The dialer goes on by itself only from an address it can't connect to.
func TestTheAgentGoesOnToTheHTTPProxysNextAddress(t *testing.T) {
	for name, first := range map[string]func(net.Conn){
		"from one that closes":        func(client net.Conn) { _ = client.Close() },
		"from one that refuses":       answering("HTTP/1.1 403 Forbidden\r\n\r\n"),
		"from one that never answers": silent,
	} {
		t.Run(name, func(t *testing.T) {
			address, asked := twoAddresses(t, first, answering("HTTP/1.1 200 OK\r\n\r\n"))
			ctx, cancel := context.WithTimeout(t.Context(), 4*time.Second)
			defer cancel()
			conn := dialInTime(ctx, t, "http://"+address)
			if got := asked(); len(got) != 2 || got[0] == got[1] || conn.RemoteAddr().String() != got[1] {
				t.Errorf("asked %v, and connected to %v, want the second of two", got, conn.RemoteAddr())
			}
		})
	}
}

// One that's slow to answer is as slow at each of its addresses, so the agent would never get through if it hung up.
func TestAnHTTPProxysAddressCanAnswerWhileTheNextIsAsked(t *testing.T) {
	nextAsked, nextLeft := make(chan struct{}), make(chan struct{})
	address, asked := twoAddresses(t, func(client net.Conn) {
		<-nextAsked
		_, _ = io.WriteString(client, "HTTP/1.1 200 OK\r\n\r\n")
	}, func(client net.Conn) {
		close(nextAsked)
		silent(client)
		close(nextLeft)
	})
	ctx, cancel := context.WithTimeout(t.Context(), 4*time.Second)
	defer cancel()
	conn := dialInTime(ctx, t, "http://"+address)
	if got := asked(); len(got) != 2 || conn.RemoteAddr().String() != got[0] {
		t.Errorf("asked %v, and connected to %v, want the first of two", got, conn.RemoteAddr())
	}
	select {
	case <-nextLeft:
	case <-ctx.Done():
		t.Error("the connection to the other address is still open")
	}
}

// localhost has two addresses, and an HTTP proxy often listens on one of them.
func TestAnHTTPProxyWhoseOtherAddressesDoNotConnectGetsAllTheTime(t *testing.T) {
	const share, slow, all = 100 * time.Millisecond, 500 * time.Millisecond, 20 * time.Second
	started := startHTTPProxy(t, func(client net.Conn) {
		time.Sleep(slow)
		_, _ = io.WriteString(client, "HTTP/1.1 200 OK\r\n\r\n")
	})
	ctx, cancel := context.WithTimeout(t.Context(), all)
	defer cancel()
	httpProxy := &httpProxy{address: started.address}
	conn, err := httpProxy.tunnelPast(ctx, "proxy.invalid:50051", nil, int(all/share))
	if err != nil {
		t.Fatal(err)
	}
	_ = conn.Close()
}

func TestATunnelNoneOfTheHTTPProxysAddressesOpens(t *testing.T) {
	address, asked := twoAddresses(
		t, answering("HTTP/1.1 403 Forbidden\r\n\r\n"), answering("HTTP/1.1 502 Bad Gateway\r\n\r\n"))
	_, err := dialThrough(t.Context(), t, "http://"+address)
	if want := "through the HTTP proxy " + address + `: it answered "403 Forbidden"`; err == nil || err.Error() != want {
		t.Errorf("got %v, want %s", err, want)
	}
	if got := asked(); len(got) != 2 || got[0] == got[1] {
		t.Errorf("asked %v, want each address once", got)
	}
}

func TestEachOfTheHTTPProxysAddressesHasAnEqualShareOfTheTimeLeft(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithTimeout(t.Context(), 20*second)
		defer cancel()
		time.Sleep(4 * second)
		for left, want := range map[int]time.Duration{1: 16 * second, 2: 8 * second, 4: 4 * second} {
			if got := shareOfTime(ctx, left); got != want {
				t.Errorf("with %d addresses left: got %v, want %v", left, got, want)
			}
		}
	})
}

// gRPC gives a connection 20 seconds, and an agent that stops gives it none.
func TestAnHTTPProxyThatNeverAnswersIsGivenUpOn(t *testing.T) {
	httpProxy := startHTTPProxy(t, func(client net.Conn) {
		_ = client.SetDeadline(time.Now().Add(10 * time.Second)) // To end a test that fails
		_, _ = io.Copy(io.Discard, client)
		_ = client.Close()
	})
	ctx, cancel := context.WithCancel(t.Context())
	go func() {
		<-httpProxy.requests
		cancel()
	}()
	started := time.Now()
	_, err := dialThrough(ctx, t, "http://"+httpProxy.address)
	if took := time.Since(started); !errors.Is(err, context.Canceled) || took > 5*time.Second {
		t.Errorf("got %v after %v, want that it was canceled at once", err, took)
	}
}

func TestAnAgentServesItsPathsThroughTheHTTPProxy(t *testing.T) {
	const endpoint = "proxy.invalid:50051"
	network := newFakeNet()
	startFakeProxy(t, network, endpoint)
	httpProxy := startHTTPProxy(t, func(client net.Conn) {
		server, err := network.dial(t.Context(), endpoint)
		if err != nil {
			return
		}
		_, _ = io.WriteString(client, "HTTP/1.1 200 OK\r\n\r\n")
		go func() { _, _ = io.Copy(server, client) }()
		_, _ = io.Copy(client, server)
	})
	t.Setenv("HTTPS_PROXY", "http://"+httpProxy.address)
	t.Setenv("NO_PROXY", "")
	config := validConfig()
	config.Proxies = []string{endpoint}
	a := newAgent(t, config)
	ctx, stop := context.WithCancel(t.Context())
	ended := make(chan error, 1)
	go func() { ended <- a.Run(ctx) }()
	for deadline := time.Now().Add(10 * time.Second); !a.Connected() && time.Now().Before(deadline); {
		time.Sleep(10 * time.Millisecond)
	}
	if !a.Connected() {
		t.Error("the agent isn't connected")
	}
	stop()
	if err := <-ended; err != nil {
		t.Errorf("Run returned %v", err)
	}
}
