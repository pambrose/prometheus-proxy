package agent

import (
	"cmp"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"os"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

// The agent's defaults, which are the JVM agent's but for the scrapes at once: it runs one, and here a slow handler
// would hold up every other path.
const (
	defaultPort                 = "50051"
	defaultScrapeTimeout        = 15 * time.Second
	defaultMaxConcurrentScrapes = 4
)

// The name a proxy's certificate is checked for when PROMETHEUS_PROXY_AUTHORITY doesn't give one, as the JVM agent's
// fromEnvironment() has it.
const defaultServerName = "prometheus-proxy"

// Config is an agent's settings. Proxies and Paths are required.
type Config struct {
	// Name is what the proxy's dashboard and service discovery call the agent. It defaults to "Unnamed-" and the
	// machine's host name.
	Name string

	// Proxies are the proxies to connect to, each a host:port, or a host alone for port 50051, in order of preference:
	// the agent moves to the next when it can't register with one, and starts from the first again when a connection
	// drops. It goes through the HTTP proxy the HTTPS_PROXY variable names, but to the hosts NO_PROXY lists.
	Proxies []string

	// Paths are what the agent serves through the proxy.
	Paths []Path

	// Token is the agent's token, for a proxy that asks for one. Without TLS, it crosses the network as it is.
	//
	// It's never part of a Config's JSON, and printing or logging a Config shows only that it's set. But fmt can't call a
	// method on an unexported field, so printing a struct that holds a Config in one shows the token.
	Token string `json:"-"`

	// TLS is how to connect with TLS, and with a client certificate if it has one. Its ServerName is the name to check
	// the proxy's certificate for, when that isn't the host the agent connects to. Without TLS, the agent connects in
	// plaintext, even to a proxy given with https://.
	TLS *tls.Config

	// Consolidated lets other agents that set it too serve the same paths, and the proxy joins their metrics.
	Consolidated bool

	// ScrapeTimeout is the longest a scrape may take, 15 seconds by default. A scrape stops sooner when Prometheus's own
	// timeout is shorter.
	ScrapeTimeout time.Duration

	// MaxConcurrentScrapes is how many scrapes run at once, 4 by default.
	MaxConcurrentScrapes int

	// Logger is where the agent logs, slog.Default() by default.
	Logger *slog.Logger
}

// String returns the settings as fmt prints a struct, but shows the token only as set.
func (c Config) String() string {
	if c.Token != "" {
		c.Token = "(set)"
	}
	type plain Config // Has no String, which fmt would call
	return fmt.Sprintf("%+v", plain(c))
}

// GoString is String, for %#v.
func (c Config) GoString() string { return "agent.Config" + c.String() }

// Path is a path the agent serves through the proxy, and the handler that answers its scrapes.
type Path struct {
	// Path is what Prometheus scrapes on the proxy, one segment, such as "orders_metrics".
	Path string

	// Handler answers each scrape of the path, called in this process, with no port. It's usually promhttp.Handler().
	//
	// A handler that panics fails its scrape, not the program, and so does one whose body isn't as long as the
	// Content-Length it set. One still running when its scrape times out is left behind, its request's context done, and
	// isn't called again until it returns.
	Handler http.Handler

	// Labels are added to the path's target in the proxy's service discovery.
	Labels map[string]string
}

// ConfigFromEnv returns a Config with the proxy, and how to reach it, from the environment, for the program to add its
// paths to:
//
//   - PROMETHEUS_PROXY sets Proxies, separated by commas.
//   - PROMETHEUS_AGENT_TOKEN sets Token.
//   - PROMETHEUS_PROXY_CERT, a certificate to trust, as PEM, on one line or not, or its base64, sets TLS, with
//     PROMETHEUS_PROXY_AUTHORITY as its ServerName, or "prometheus-proxy" without one.
//
// These are the variables, with the meanings, that the JVM agent's fromEnvironment() reads. One that isn't set, or is
// blank, leaves its field empty, so a program that is meant to run without a proxy can look for one in Proxies.
func ConfigFromEnv() (Config, error) {
	config := Config{
		Proxies: listed(os.Getenv("PROMETHEUS_PROXY")),
		Token:   strings.TrimSpace(os.Getenv("PROMETHEUS_AGENT_TOKEN")),
	}
	if cert := strings.TrimSpace(os.Getenv("PROMETHEUS_PROXY_CERT")); cert != "" {
		trusted, ok := certPool(cert)
		if !ok {
			return Config{}, errors.New("agent: PROMETHEUS_PROXY_CERT holds no certificate, as PEM or its base64")
		}
		serverName := cmp.Or(strings.TrimSpace(os.Getenv("PROMETHEUS_PROXY_AUTHORITY")), defaultServerName)
		config.TLS = &tls.Config{RootCAs: trusted, ServerName: serverName, MinVersion: tls.VersionTLS12}
	}
	return config, nil
}

// listed returns what a list separated by commas names, without the blanks.
func listed(list string) []string {
	var names []string
	for name := range strings.SplitSeq(list, ",") {
		if name = strings.TrimSpace(name); name != "" {
			names = append(names, name)
		}
	}
	return names
}

func certPool(cert string) (*x509.CertPool, bool) {
	pool := x509.NewCertPool()
	// docker run --env-file passes a value on with the quotes around it
	cert = strings.Trim(cert, "\"' \t\r\n")
	// PEM on one line has \n for its line breaks
	if pool.AppendCertsFromPEM([]byte(strings.ReplaceAll(cert, `\n`, "\n"))) {
		return pool, true
	}
	// base64 wraps its lines, which the decoder takes only as line breaks, not as spaces
	pem, err := base64.StdEncoding.DecodeString(strings.Join(strings.Fields(cert), ""))
	return pool, err == nil && pool.AppendCertsFromPEM(pem)
}

// parseEndpoint returns a proxy's address as host:port, which spec gives with or without the port, and with or without a
// scheme, which is dropped.
func parseEndpoint(spec string) (string, error) {
	endpoint, err := parseAddress(urlScheme.ReplaceAllString(strings.TrimSpace(spec), ""), defaultPort)
	if err != nil {
		return "", fmt.Errorf("proxy %q %w", spec, err)
	}
	return endpoint, nil
}

var urlScheme = regexp.MustCompile(`^(?i:https?)://`)

// parseAddress returns address as host:port, with portIfNone if it has none, or what is wrong with it. That never
// quotes it: in an HTTP proxy's URL with its host left out, the port is the password.
func parseAddress(address, portIfNone string) (string, error) {
	host, port, err := splitAddress(address, portIfNone)
	if err != nil || strings.ContainsFunc(host, unusableInHost) {
		return "", errors.New("isn't a host and port")
	}
	if host == "" {
		return "", errors.New("has no host")
	}
	// Only an IPv6 address has a colon
	if strings.Contains(host, ":") && !ipAddress(host).IsValid() {
		return "", errors.New("isn't a host and port")
	}
	if number, err := strconv.ParseUint(port, 10, 16); err != nil || number == 0 {
		return "", errors.New("has a port that isn't from 1 to 65535")
	}
	return net.JoinHostPort(host, port), nil
}

// splitAddress returns the host and port of an address, which may leave out the port, and an IPv6 host's brackets then.
func splitAddress(address, portIfNone string) (host, port string, err error) {
	unbracketed := strings.TrimSuffix(strings.TrimPrefix(address, "["), "]")
	switch {
	case address == "["+unbracketed+"]":
		return unbracketed, portIfNone, nil
	case unbracketed != address || strings.Count(address, ":") == 1:
		return net.SplitHostPort(address)
	default:
		return address, portIfNone, nil
	}
}

// A byte that isn't UTF-8, which the endpoints an agent tells its proxy have to be, comes as a RuneError.
func unusableInHost(r rune) bool {
	return r == '/' || r == '@' || r == utf8.RuneError || unusableInPath(r)
}

// The names every Prometheus version takes in service discovery: one it refuses would fail the proxy's whole response.
var labelName = regexp.MustCompile(`^[a-zA-Z_][a-zA-Z0-9_]*$`)

// labelsJSON returns labels as the proxy takes them, a JSON object of strings.
func labelsJSON(labels map[string]string) (string, error) {
	for name := range labels {
		if !labelName.MatchString(name) {
			return "", fmt.Errorf("the label name %q isn't one Prometheus takes", name)
		}
	}
	if len(labels) == 0 {
		return "{}", nil
	}
	encoded, err := json.Marshal(labels)
	return string(encoded), err
}

// What a server may take for a slash, and for a dot.
var (
	slash      = regexp.MustCompile(`(?i)[/\\]|%2f|%5c`)
	encodedDot = regexp.MustCompile(`(?i)%2e`)
)

// pathProblem returns why the proxy would refuse path, a path without its leading slash, or "" when it wouldn't, so a
// mistake shows as the program starts. The rules are the JVM agent's (AgentValues.pathProblem).
func pathProblem(path string) string {
	segment, _, _ := strings.Cut(encodedDot.ReplaceAllString(path, "."), ";")
	switch {
	case path == "":
		return "is blank"
	case !utf8.ValidString(path):
		return "isn't UTF-8"
	case strings.ContainsFunc(path, unusableInPath):
		return "has a space, or a control, formatting, '?' or '#' character, which a scrape's request can't"
	case slash.MatchString(path):
		return "isn't one segment, with no slash after the first"
	case segment == "." || segment == "..":
		return "is one a server resolves to another path"
	default:
		return ""
	}
}

func unusableInPath(r rune) bool {
	return r == '?' || r == '#' || unicode.In(r, unicode.Cc, unicode.Cf, unicode.Z)
}

// Whether a gRPC header takes value: it takes printable ASCII alone, and fails the call otherwise.
func isHeaderValue(value string) bool {
	return !strings.ContainsFunc(value, func(r rune) bool { return r < ' ' || r > '~' })
}
