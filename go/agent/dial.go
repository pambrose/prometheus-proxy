package agent

import (
	"bufio"
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"math"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"slices"
	"strings"
	"syscall"
	"time"

	"google.golang.org/grpc"
)

// The most of an HTTP proxy's answer the agent reads.
const maxHTTPProxyAnswer = 8192

// network is how the agent gets out of the network it's on, as the variables that other programs read too describe it:
// HTTPS_PROXY names the HTTP proxy to go through, and NO_PROXY the hosts to reach without it.
//
// gRPC follows the two itself, but it takes any URL for an http:// one, so it sends the login in an https:// one in the
// clear, dials port 443 when the URL gives none, and reads less in NO_PROXY than the other agents do.
type network struct {
	httpProxy *httpProxy // Nil without one the agent can use
	noProxy   noProxy
}

// networkFrom returns the network an agent that connects to endpoints is on, from its environment. The variables are
// set for a whole machine, perhaps for other programs, so an HTTP proxy the agent can't use is ignored, with a warning
// if it would have been used.
func networkFrom(getenv func(string) string, endpoints []string, log *slog.Logger) network {
	_, list := firstSet(getenv, "NO_PROXY", "no_proxy")
	n := network{noProxy: parseNoProxy(list)}
	name, value := firstSet(getenv, "HTTPS_PROXY", "https_proxy")
	if name == "" {
		return n
	}
	var err error
	n.httpProxy, err = parseHTTPProxy(value)
	isProxied := func(endpoint string) bool { return !n.noProxy.covers(endpoint) }
	if err != nil && slices.ContainsFunc(endpoints, isProxied) {
		log.Warn("Ignoring the HTTP proxy in the environment, so the agent connects to its proxy directly",
			"variable", name, "error", err)
	}
	return n
}

// firstSet returns the first of the variables that isn't blank, and its value. The capitals go first, as Go's programs
// have it.
func firstSet(getenv func(string) string, names ...string) (name, value string) {
	for _, name := range names {
		if value := strings.TrimSpace(getenv(name)); value != "" {
			return name, value
		}
	}
	return "", ""
}

// route returns the gRPC target for an endpoint, and how gRPC dials it.
func (n network) route(endpoint string) (target string, dialer grpc.DialOption) {
	escaped := url.PathEscape(endpoint) // A target is a URL, where the % before an IPv6 address's zone starts an escape
	if n.httpProxy == nil || n.noProxy.covers(endpoint) {
		return "dns:///" + escaped, grpc.WithNoProxy()
	}
	// The name goes to the HTTP proxy as it is, since this machine may not be able to look it up
	return "passthrough:///" + escaped, grpc.WithContextDialer(n.httpProxy.dial)
}

// httpProxy is the HTTP proxy that is the way out of the network.
type httpProxy struct {
	address string // Its host:port
	login   string // The header that logs in, or "" without a login
}

// parseHTTPProxy returns the HTTP proxy that spec names, as http://user:password@host:port, all but the host optional,
// or why the agent can't use it. An @ left as it is in the password is the password's, as the last one ends it. No
// error quotes spec: in one with no @, the password is where the port is.
func parseHTTPProxy(spec string) (*httpProxy, error) {
	scheme, authority, found := strings.Cut(spec, "://")
	if !found {
		scheme, authority = "http", spec
	}
	if !strings.EqualFold(scheme, "http") {
		return nil, errors.New("the agent reaches an HTTP proxy only over http://")
	}
	at := strings.LastIndex(authority, "@")
	address, err := parseAddress(strings.TrimSuffix(authority[at+1:], "/"), "80")
	if err != nil {
		return nil, errors.New("it isn't a URL such as http://host:port or http://user:password@host:port")
	}
	if at < 0 {
		return &httpProxy{address: address}, nil
	}
	login, err := basicAuth(authority[:at])
	if err != nil {
		return nil, err
	}
	return &httpProxy{address: address, login: login}, nil
}

// basicAuth returns the header that logs in to an HTTP proxy with login, a URL's user:password, each percent-encoded.
func basicAuth(login string) (string, error) {
	user, password, _ := strings.Cut(login, ":")
	user, userErr := url.PathUnescape(user)
	password, passwordErr := url.PathUnescape(password)
	if userErr != nil || passwordErr != nil { // They quote the login
		return "", errors.New("it has a % in its user name or password that isn't written as %25")
	}
	if strings.Contains(user, ":") {
		return "", errors.New("it has a ':' in its user name, which HTTP Basic auth can't send")
	}
	return "Proxy-Authorization: Basic " + base64.StdEncoding.EncodeToString([]byte(user+":"+password)) + "\r\n", nil
}

// dial connects to an endpoint through the HTTP proxy.
func (p *httpProxy) dial(ctx context.Context, endpoint string) (net.Conn, error) {
	conn, err := p.tunnel(ctx, endpoint)
	if err != nil {
		return nil, fmt.Errorf("through the HTTP proxy %s: %w", p.address, err)
	}
	return conn, nil
}

// tunnel asks the HTTP proxy for a tunnel to endpoint, at each address of its name until one gives it, and returns why
// the first didn't if none does.
func (p *httpProxy) tunnel(ctx context.Context, endpoint string) (net.Conn, error) {
	host, _, _ := net.SplitHostPort(p.address)
	addresses, err := net.DefaultResolver.LookupHost(ctx, host)
	if err != nil {
		return nil, err
	}
	return p.tunnelPast(ctx, endpoint, nil, len(addresses))
}

// tunnelPast asks for a tunnel at one of the addresses left, none of them one of tried, and then at the others. The
// dialer goes on by itself from an address it can't connect to, and tunnelPast from one that takes the connection and
// gives no tunnel, as a load balancer with nothing behind it does. The others are also asked once an address has had its
// share of the time, since it may never answer. It still can, though: a slow HTTP proxy is as slow at its other
// addresses.
func (p *httpProxy) tunnelPast(ctx context.Context, endpoint string, tried []string, left int) (net.Conn, error) {
	conn, err := p.dialPast(ctx, tried)
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	others := make(chan net.Conn, 1) // The tunnel another address gave, or nil
	askOthers := func() {
		other := p.tunnelAtOthers(ctx, endpoint, append(tried, conn.RemoteAddr().String()), left-1)
		if other != nil {
			_ = conn.Close() // Ends the wait for this one's answer
		}
		others <- other
	}
	turn := time.AfterFunc(shareOfTime(ctx, left), askOthers)
	tunnel, err := p.askUntilDone(ctx, conn, endpoint)
	if turn.Stop() { // Before the others were asked
		if err == nil {
			return tunnel, nil
		}
		askOthers()
	} else if err == nil {
		cancel() // The others needn't answer now
	}
	if other := <-others; other != nil {
		return other, nil
	}
	return tunnel, err
}

// tunnelAtOthers returns a tunnel from one of the addresses left, none of them one of tried, or nil if they give none.
func (p *httpProxy) tunnelAtOthers(ctx context.Context, endpoint string, tried []string, left int) net.Conn {
	if left == 0 {
		return nil
	}
	conn, _ := p.tunnelPast(ctx, endpoint, tried, left)
	return conn
}

// shareOfTime returns how much of the time ctx leaves is for each of the addresses left.
func shareOfTime(ctx context.Context, left int) time.Duration {
	deadline, ok := ctx.Deadline()
	if !ok {
		return math.MaxInt64
	}
	return time.Until(deadline) / time.Duration(left)
}

// dialPast connects to the HTTP proxy at an address that isn't one of tried.
func (p *httpProxy) dialPast(ctx context.Context, tried []string) (net.Conn, error) {
	dialer := net.Dialer{Control: func(_, address string, _ syscall.RawConn) error {
		if slices.Contains(tried, address) {
			return errors.New("it was asked for a tunnel already")
		}
		return nil
	}}
	return dialer.DialContext(ctx, "tcp", p.address)
}

// askUntilDone returns conn once it's a tunnel, and closes it if the HTTP proxy opens none, or hasn't answered when ctx is
// done.
func (p *httpProxy) askUntilDone(ctx context.Context, conn net.Conn, endpoint string) (net.Conn, error) {
	release := context.AfterFunc(ctx, func() { _ = conn.Close() })
	err := p.ask(conn, endpoint)
	if !release() {
		return nil, ctx.Err()
	}
	if err != nil {
		_ = conn.Close()
		return nil, err
	}
	return conn, nil
}

// ask asks the HTTP proxy, with HTTP CONNECT, for a tunnel to endpoint, whose name it looks up.
func (p *httpProxy) ask(conn net.Conn, endpoint string) error {
	if _, err := fmt.Fprintf(conn, "CONNECT %s HTTP/1.1\r\nHost: %[1]s\r\n%s\r\n", endpoint, p.login); err != nil {
		return err
	}
	limited := &io.LimitedReader{R: byteReader{conn}, N: maxHTTPProxyAnswer}
	answer, err := http.ReadResponse(bufio.NewReader(limited), &http.Request{Method: http.MethodConnect})
	switch {
	case err != nil && limited.N == 0:
		return errors.New("its answer is too long")
	case err != nil:
		return fmt.Errorf("its answer: %w", err)
	case answer.StatusCode/100 != 2:
		return fmt.Errorf("it answered %q", answer.Status)
	}
	return nil
}

// byteReader reads a byte at a time, so what comes right behind the HTTP proxy's answer stays unread. That can be the
// start of what the agent's proxy says, since without TLS that one speaks as soon as it's connected. To read it, and
// wrap the connection to give it back, would cost a 32 KB buffer, which gRPC on Linux needs for all but TCP's own.
type byteReader struct{ io.Reader }

func (r byteReader) Read(b []byte) (int, error) { return r.Reader.Read(b[:min(len(b), 1)]) }

// noProxy is the hosts NO_PROXY lists, which are dialed directly, read as the JVM agent reads them (NoProxy.kt). This
// machine always is one. No name is looked up, so a range holds only a host given as an address.
type noProxy []directHost

// directHost is an entry of NO_PROXY: a name, an address, a range, or *, and the one port it's for, or "" for any.
type directHost struct{ host, port string }

func parseNoProxy(list string) noProxy {
	var hosts noProxy
	// A value from a file or a YAML block ends in a line break
	for _, entry := range strings.Fields(strings.ReplaceAll(strings.ToLower(list), ",", " ")) {
		if host, port, err := splitAddress(entry, ""); err == nil && host != "" {
			hosts = append(hosts, directHost{host, port})
		}
	}
	return hosts
}

func (n noProxy) covers(endpoint string) bool {
	host, port, _ := net.SplitHostPort(strings.ToLower(endpoint))
	host = strings.TrimSuffix(host, ".")
	address := ipAddress(host)
	if host == "localhost" || address.IsLoopback() {
		return true
	}
	return slices.ContainsFunc(n, func(d directHost) bool {
		return (d.port == "" || d.port == port) && d.covers(host, address)
	})
}

// covers says whether the entry is for host, whose address is the zero one when it's a name.
func (d directHost) covers(host string, address netip.Addr) bool {
	suffix := strings.TrimPrefix(d.host, "*")
	switch {
	case d.host == "*":
		return true
	case address.IsValid():
		network, _ := netip.ParsePrefix(d.host) // The zero one, which has no address in it, when it isn't a range
		return network.Contains(address) || address == ipAddress(d.host)
	case strings.HasPrefix(suffix, "."):
		return strings.HasSuffix(host, suffix)
	default:
		return host == suffix || strings.HasSuffix(host, "."+suffix)
	}
}

// ipAddress returns text as an IP address without its zone, an IPv4 one written as IPv6 being the same, or the zero one
// for a name.
func ipAddress(text string) netip.Addr {
	address, _ := netip.ParseAddr(text)
	return address.Unmap().WithZone("")
}
