package agent

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"strings"
	"testing"
	"time"
)

// fakeHTTPProxy is an HTTP proxy that keeps each request for a tunnel, then answers it as a test says.
type fakeHTTPProxy struct {
	address  string
	requests chan *http.Request
}

func startHTTPProxy(t *testing.T, answer func(client net.Conn)) *fakeHTTPProxy {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = listener.Close() })
	p := &fakeHTTPProxy{address: listener.Addr().String(), requests: make(chan *http.Request, 10)}
	go func() {
		for {
			client, err := listener.Accept()
			if err != nil {
				return
			}
			t.Cleanup(func() { _ = client.Close() })
			go func() {
				request, err := http.ReadRequest(bufio.NewReader(client))
				if err == nil {
					p.requests <- request
					answer(client)
				}
			}()
		}
	}()
	return p
}

func answering(answer string) func(net.Conn) {
	return func(client net.Conn) { _, _ = io.WriteString(client, answer) }
}

// The agent did what gRPC does with one: it sent its request, and the login with it, in the clear to the TLS port.
func TestALoginIsNotSentToAnHTTPProxyTheAgentCannotUse(t *testing.T) {
	httpProxy := startHTTPProxy(t, answering("HTTP/1.1 200 OK\r\n\r\n"))
	t.Setenv("HTTPS_PROXY", "https://user:secret@"+httpProxy.address)
	var logged bytes.Buffer
	config := validConfig()
	config.Proxies = []string{"proxy.invalid"}
	config.Logger = slog.New(slog.NewTextHandler(&logged, nil))
	a, err := New(config)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(logged.String(), "HTTPS_PROXY") || strings.Contains(logged.String(), "secret") {
		t.Errorf("got the log %q, want a warning that names the variable, not its login", &logged)
	}

	ended := make(chan error, 1)
	go func() { _, err := a.connect(t.Context()); ended <- err }()
	select {
	case request := <-httpProxy.requests:
		login := request.Header.Get("Proxy-Authorization")
		t.Errorf("the agent sent %s %s, with the login %q", request.Method, request.Host, login)
	case err := <-ended:
		if err == nil || strings.Contains(err.Error(), "secret") {
			t.Errorf("connecting gave %v", err)
		}
	case <-time.After(10 * time.Second):
		t.Error("the agent is still connecting")
	}
}

// networkWith returns the network of an agent that connects to endpoints, with these variables, and what it logged.
func networkWith(variables map[string]string, endpoints ...string) (network, string) {
	var logged bytes.Buffer
	getenv := func(name string) string { return variables[name] }
	n := networkFrom(getenv, endpoints, slog.New(slog.NewTextHandler(&logged, nil)))
	return n, logged.String()
}

// isProxied says whether the agent goes to an endpoint through an HTTP proxy.
func (n network) isProxied(endpoint string) bool {
	target, _ := n.route(endpoint)
	return strings.HasPrefix(target, "passthrough:")
}

// The table has NoProxyTest.kt's rows, so one value means the same to every agent.
func TestNoProxyIsReadAsTheJVMAgentDoes(t *testing.T) {
	covers := func(noProxy, host string) bool { return parseNoProxy(noProxy).covers(net.JoinHostPort(host, "50051")) }
	for _, host := range []string{
		"localhost", "LOCALHOST", "localhost.", "127.0.0.1", "127.9.9.9", "::1", "::ffff:127.0.0.1",
	} {
		if !covers("", host) {
			t.Errorf("%s isn't dialed directly", host)
		}
	}
	for _, c := range []struct {
		noProxy, host string
		want          bool
	}{
		{"", "proxy.example.com", false},
		{"", "10.0.0.5", false},
		{"", "localhost.example.com", false},
		{"", "fd00::1", false},
		{"example.com", "example.com", true},
		{"Example.COM", "Proxy.example.com", true},
		{"example.com", "proxy.example.com.", true},
		{"example.com", "notexample.com", false},
		{"example.com", "example.com.evil.net", false},
		{".example.com", "proxy.example.com", true},
		{".example.com", "example.com", false},
		{"*.example.com", "proxy.example.com", true},
		{"*.example.com", "example.com", false},
		{"*", "proxy.example.com", true},
		{"*", "10.0.0.5", true},
		{"*:50051", "10.0.0.5", true},
		{"*:443", "10.0.0.5", false},
		{"10.0.0.5", "10.0.0.5", true},
		{"10.0.0.5", "10.0.0.50", false},
		{"10.0.0.5", "::ffff:10.0.0.5", true},
		{"10.0.0.0/8", "10.200.3.4", true},
		{"10.0.0.0/8", "11.0.0.1", false},
		{"10.0.0.0/8:50051", "10.200.3.4", true},
		{"10.0.0.0/8:443", "10.200.3.4", false},
		{"10.1.2.3/8", "10.200.3.4", true},
		{"192.168.4.0/22", "192.168.7.255", true},
		{"192.168.4.0/22", "192.168.8.0", false},
		{"0.0.0.0/0", "8.8.8.8", true},
		{"10.0.0.5/32", "10.0.0.5", true},
		{"10.0.0.5/32", "10.0.0.4", false},
		{"fd00::/8", "fd12::1", true},
		{"fd00::/8", "fe80::1", false},
		{"fe80::/10", "fe80::1%eth0", true},
		{"::/0", "fe80::1", true},
		{"FD00::1", "fd00:0::1", true},
		{"10.0.0.0/8", "proxy.example.com", false},
		{"0.0.0.0/0", "fd00::1", false},
		{"example.com:50051", "proxy.example.com", true},
		{"example.com:443", "proxy.example.com", false},
		{"[fd00::1]:50051", "fd00::1", true},
		{"[fd00::1]:443", "fd00::1", false},
		{"a.net, example.com ,b.net", "example.com", true},
		{"a.net example.com", "example.com", true},
		{",, ,", "example.com", false},
		{"example.com:port,[fd00::1,10.0.0.0/99,10.0.0.0/x,junk/8", "10.0.0.1", false},
		{"example.com:port,b.net", "b.net", true},
		{"example.com\n", "proxy.example.com", true},
		{"example.com\r\n", "proxy.example.com", true},
		{"*\n", "proxy.example.com", true},
		{"a.net,\nexample.com", "proxy.example.com", true},
		{"a.net\nexample.com\nb.net", "proxy.example.com", true},
		{"10.0.0.0/8\n", "10.200.3.4", true},
		{"example.com:50051\n", "example.com", true},
		{"\n", "example.com", false},
	} {
		if got := covers(c.noProxy, c.host); got != c.want {
			t.Errorf("NO_PROXY=%q, %s: got %t, want %t", c.noProxy, c.host, got, c.want)
		}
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
		"https://squid:3128",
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
	const endpoint = "proxy.invalid:50051"
	n, logged := networkWith(map[string]string{"HTTPS_PROXY": url}, endpoint)
	if !n.isProxied(endpoint) {
		t.Fatalf("the agent doesn't go through %s: %s", url, logged)
	}
	return n.httpProxy.dial(ctx, endpoint)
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
	for _, want := range []string{"tunneled", "echoed"} {
		if want == "echoed" {
			_, _ = io.WriteString(conn, want)
		}
		got := make([]byte, len(want))
		if _, err := io.ReadFull(conn, got); err != nil || string(got) != want {
			t.Errorf("read %q, %v, want %q", got, err, want)
		}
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
	a, err := New(config)
	if err != nil {
		t.Fatal(err)
	}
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
