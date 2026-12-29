package agent

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"slices"
	"strings"
	"unicode"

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
	isProxied := func(endpoint string) bool { return !n.noProxy.covers(endpoint) }
	if name == "" || !slices.ContainsFunc(endpoints, isProxied) {
		return n
	}
	httpProxy, err := parseHTTPProxy(value)
	if err != nil {
		log.Warn("Ignoring the HTTP proxy in the environment, so the agent connects to its proxy directly",
			"variable", name, "error", err)
		return n
	}
	n.httpProxy = httpProxy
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

func (p *httpProxy) tunnel(ctx context.Context, endpoint string) (net.Conn, error) {
	conn, err := new(net.Dialer).DialContext(ctx, "tcp", p.address)
	if err != nil {
		return nil, err
	}
	// The HTTP proxy may never answer
	release := context.AfterFunc(ctx, func() { _ = conn.Close() })
	early, err := p.ask(conn, endpoint)
	if !release() {
		err = ctx.Err()
	}
	if err != nil {
		_ = conn.Close()
		return nil, err
	}
	return &tunnel{Conn: conn, reader: io.MultiReader(bytes.NewReader(early), conn)}, nil
}

// ask asks the HTTP proxy, with HTTP CONNECT, for a tunnel to endpoint, whose name it looks up, and returns what came
// right behind its answer. That can be the start of what the agent's proxy says, since without TLS that one speaks as
// soon as it's connected.
func (p *httpProxy) ask(conn net.Conn, endpoint string) (early []byte, err error) {
	if _, err := fmt.Fprintf(conn, "CONNECT %s HTTP/1.1\r\nHost: %[1]s\r\n%s\r\n", endpoint, p.login); err != nil {
		return nil, err
	}
	limited := &io.LimitedReader{R: conn, N: maxHTTPProxyAnswer}
	reader := bufio.NewReader(limited)
	answer, err := http.ReadResponse(reader, &http.Request{Method: http.MethodConnect})
	switch {
	case err != nil && limited.N == 0:
		return nil, errors.New("its answer is too long")
	case err != nil:
		return nil, fmt.Errorf("its answer: %w", err)
	case answer.StatusCode/100 != 2:
		return nil, fmt.Errorf("it answered %q", answer.Status)
	}
	return reader.Peek(reader.Buffered())
}

// tunnel is a connection through an HTTP proxy.
type tunnel struct {
	net.Conn
	reader io.Reader // What came with the HTTP proxy's answer, then what the connection has
}

func (t *tunnel) Read(b []byte) (int, error) { return t.reader.Read(b) }

// noProxy is the hosts NO_PROXY lists, which are dialed directly, read as the JVM agent reads them (NoProxy.kt). This
// machine always is one. No name is looked up, so a range holds only a host given as an address.
type noProxy []directHost

// directHost is an entry of NO_PROXY: a name, an address, a range, or *, and the one port it's for, or "" for any.
type directHost struct{ host, port string }

func parseNoProxy(list string) noProxy {
	var hosts noProxy
	// A value from a file or a YAML block ends in a line break
	for _, entry := range strings.FieldsFunc(strings.ToLower(list), func(r rune) bool {
		return r == ',' || unicode.IsSpace(r)
	}) {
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
		network, err := netip.ParsePrefix(d.host)
		return err == nil && network.Contains(address) || address == ipAddress(d.host)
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
