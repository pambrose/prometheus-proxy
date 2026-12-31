package agent

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/pem"
	"fmt"
	"log/slog"
	"math/big"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"
)

func noMetrics(http.ResponseWriter, *http.Request) {}

func validConfig() Config {
	return Config{
		Name:    "orders",
		Proxies: []string{"proxy.example.com"},
		Paths:   []Path{{Path: "orders_metrics", Handler: http.HandlerFunc(noMetrics)}},
	}
}

func TestNewTakesEndpointsAsTheJVMAgentDoes(t *testing.T) {
	for given, want := range map[string]string{
		"proxy.example.com":               "proxy.example.com:50051",
		"proxy.example.com:443":           "proxy.example.com:443",
		" proxy.example.com:443 ":         "proxy.example.com:443",
		"https://proxy.example.com:50440": "proxy.example.com:50440",
		"HTTP://proxy.example.com":        "proxy.example.com:50051",
		"10.0.0.1:50051":                  "10.0.0.1:50051",
		"[::1]:50052":                     "[::1]:50052",
		"[::1]":                           "[::1]:50051",
		"::1":                             "[::1]:50051",
		"[fe80::1%eth0]:50052":            "[fe80::1%eth0]:50052",
		"fe80::1%eth0":                    "[fe80::1%eth0]:50051",
	} {
		config := validConfig()
		config.Proxies = []string{given}
		a, err := New(config)
		if err != nil {
			t.Errorf("%q: %v", given, err)
			continue
		}
		if got := a.ProxyEndpoint(); got != want {
			t.Errorf("%q: got %q, want %q", given, got, want)
		}
	}
}

func TestNewRefusesASettingThatCannotWork(t *testing.T) {
	for name, c := range map[string]struct {
		change func(*Config)
		want   string
	}{
		"no proxy":             {func(c *Config) { c.Proxies = nil }, "no proxy"},
		"blank proxy":          {func(c *Config) { c.Proxies = []string{" "} }, "no host"},
		"port not a number":    {func(c *Config) { c.Proxies = []string{"host:http"} }, `"host:http" has a port`},
		"port out of range":    {func(c *Config) { c.Proxies = []string{"host:65536"} }, `"host:65536" has a port`},
		"no host":              {func(c *Config) { c.Proxies = []string{":50051"} }, "no host"},
		"two ports":            {func(c *Config) { c.Proxies = []string{"host:50051:50051"} }, `"host:50051:50051" isn't`},
		"address after a host": {func(c *Config) { c.Proxies = []string{"host/path:50051"} }, `"host/path:50051"`},
		"host not UTF-8":       {func(c *Config) { c.Proxies = []string{"host", "h\xffst"} }, `"h\xffst"`},
		"second proxy":         {func(c *Config) { c.Proxies = []string{"host", "host:"} }, `"host:"`},
		"no path":              {func(c *Config) { c.Paths = nil }, "no path"},
		"no handler":           {func(c *Config) { c.Paths[0].Handler = nil }, `"orders_metrics" has no handler`},
		"path taken twice": {func(c *Config) {
			c.Paths = append(c.Paths, Path{Path: "/orders_metrics", Handler: http.HandlerFunc(noMetrics)})
		}, `"orders_metrics" is given twice`},
		"path of two segments": {func(c *Config) { c.Paths[0].Path = "a/b" }, "one segment"},
		"label name":           {func(c *Config) { c.Paths[0].Labels = map[string]string{"a-b": "c"} }, `label name "a-b"`},
		"token with a line":    {func(c *Config) { c.Token = "secret\n" }, "token"},
		"negative timeout":     {func(c *Config) { c.ScrapeTimeout = -time.Second }, "ScrapeTimeout"},
		"negative concurrency": {func(c *Config) { c.MaxConcurrentScrapes = -1 }, "MaxConcurrentScrapes"},
	} {
		t.Run(name, func(t *testing.T) {
			config := validConfig()
			c.change(&config)
			_, err := New(config)
			if err == nil {
				t.Fatal("New took it")
			}
			if !strings.Contains(err.Error(), c.want) {
				t.Errorf("got %q, want it to name %q", err, c.want)
			}
			if strings.Contains(err.Error(), "secret") {
				t.Errorf("the error shows the token: %q", err)
			}
		})
	}
}

func TestNewReportsEveryProblemAtOnce(t *testing.T) {
	_, err := New(Config{Paths: []Path{{Path: "a/b"}}})
	for _, want := range []string{"no proxy", "one segment", "has no handler"} {
		if err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("got %v, want it to name %q", err, want)
		}
	}
}

func TestPathProblem(t *testing.T) {
	for _, path := range []string{"metrics", "app.metrics", "métriques", "a-b_c~d", "...", "a%20b", "a;b"} {
		if problem := pathProblem(path); problem != "" {
			t.Errorf("%q: refused as %q", path, problem)
		}
	}
	for _, path := range []string{
		"", "a/b", `a\b`, "a%2Fb", "a%5cb", ".", "..", "%2e.", "..;x", "a b", "a\u00a0b", "a\nb", "a\x7fb", "a?b", "a#b",
		"a\u202eb", "a\u2028b", "a\xffb",
	} {
		if pathProblem(path) == "" {
			t.Errorf("%q: taken", path)
		}
	}
}

func TestPathLabelsAreSentAsJSON(t *testing.T) {
	config := validConfig()
	config.Paths[0].Labels = map[string]string{"team": `a "b" é`, "env": "prod"}
	config.Paths = append(config.Paths, Path{Path: "/other", Handler: http.HandlerFunc(noMetrics)})
	a := newAgent(t, config)
	if got, want := a.paths[0].labels, `{"env":"prod","team":"a \"b\" é"}`; got != want {
		t.Errorf("got %s, want %s", got, want)
	}
	if got := a.paths[1]; got.labels != "{}" || got.name != "other" {
		t.Errorf("got %q with labels %s, want other with {}", got.name, got.labels)
	}
}

func TestDefaults(t *testing.T) {
	config := validConfig()
	config.Name = ""
	a := newAgent(t, config)
	host, _ := os.Hostname()
	if want := "Unnamed-" + host; a.config.Name != want {
		t.Errorf("got the name %q, want %q", a.config.Name, want)
	}
	if a.config.ScrapeTimeout != 15*time.Second || a.config.MaxConcurrentScrapes != 4 {
		t.Errorf("got %v and %d scrapes at once, want 15s and 4", a.config.ScrapeTimeout, a.config.MaxConcurrentScrapes)
	}
}

// The JVM agent warns of it too.
func TestATokenWithoutTLSIsWarnedOf(t *testing.T) {
	for name, c := range map[string]struct {
		change func(*Config)
		warned bool
	}{
		"token":         {func(c *Config) { c.Token = "secret" }, true},
		"token and TLS": {func(c *Config) { c.Token, c.TLS = "secret", &tls.Config{MinVersion: tls.VersionTLS12} }, false},
		"no token":      {func(*Config) {}, false},
	} {
		t.Run(name, func(t *testing.T) {
			var logged bytes.Buffer
			config := validConfig()
			config.Logger = slog.New(slog.NewTextHandler(&logged, nil))
			c.change(&config)
			newAgent(t, config)
			if got := strings.Contains(logged.String(), "level=WARN"); got != c.warned {
				t.Errorf("warned: %t, want %t: %s", got, c.warned, logged.String())
			}
			if strings.Contains(logged.String(), "secret") {
				t.Errorf("the log has the token: %s", logged.String())
			}
		})
	}
}

// The scheme is dropped, and sets nothing up.
func TestHTTPSWithoutTLSIsWarnedOf(t *testing.T) {
	for name, c := range map[string]struct {
		proxy  string
		tls    *tls.Config
		warned bool
	}{
		"https":         {"HTTPS://two.example.com:443", nil, true},
		"https and TLS": {"https://two.example.com:443", &tls.Config{MinVersion: tls.VersionTLS12}, false},
		"http":          {"http://two.example.com:443", nil, false},
	} {
		t.Run(name, func(t *testing.T) {
			var logged bytes.Buffer
			config := validConfig()
			config.Proxies = append(config.Proxies, c.proxy)
			config.TLS = c.tls
			config.Logger = slog.New(slog.NewTextHandler(&logged, nil))
			newAgent(t, config)
			said := strings.Contains(logged.String(), "given with https://, but the agent has no TLS") &&
				strings.Contains(logged.String(), "proxy=two.example.com:443")
			if said != c.warned || strings.Count(logged.String(), "level=WARN") > 1 {
				t.Errorf("got the log %q", logged.String())
			}
		})
	}
}

// Programs log their settings as they start, and what holds them, and a log can't be taken back.
func TestPrintingTheSettingsOrTheAgentDoesNotShowTheToken(t *testing.T) {
	config := validConfig()
	config.Token = "secret"
	config.Paths = nil // JSON can't have a function in it, and would fail before it got to the token
	settings := struct {
		Port  int
		Agent Config
	}{8080, config}
	running := validConfig()
	running.Token = "secret"
	running.Logger = slog.New(slog.DiscardHandler)
	a := newAgent(t, running)
	program := struct{ Agent *Agent }{a}

	for name, value := range map[string]any{
		"a Config": config, "a *Config": &config, "a struct with a Config": settings, "a list of them": []Config{config},
		"an Agent": a, "a struct with an Agent": program,
	} {
		printed := map[string]string{}
		for _, verb := range []string{"%v", "%+v", "%#v", "%s", "%q"} {
			printed[verb] = fmt.Sprintf(verb, value)
		}
		var logged bytes.Buffer
		slog.New(slog.NewTextHandler(&logged, nil)).Info("starting", "value", value)
		printed["slog's text"] = logged.String()
		logged.Reset()
		slog.New(slog.NewJSONHandler(&logged, nil)).Info("starting", "value", value)
		printed["slog's JSON"] = logged.String()
		for how, text := range printed {
			if text == "" || strings.Contains(text, "secret") {
				t.Errorf("%s in %s: got %s", name, how, text)
			}
		}
	}

	if got := fmt.Sprint(config); !strings.Contains(got, "Name:orders") || !strings.Contains(got, "Token:(set)") {
		t.Errorf("got %s, want the settings, and that the token is set", got)
	}
	config.Token = ""
	if got := fmt.Sprint(config); !strings.Contains(got, "Token: ") {
		t.Errorf("got %s, want a token that isn't set", got)
	}
	if got, want := fmt.Sprint(a), `agent "orders" at proxy.example.com:50051`; got != want {
		t.Errorf("got %s, want %s", got, want)
	}
}

func clearEnv(t *testing.T) {
	for _, name := range []string{
		"PROMETHEUS_PROXY", "PROMETHEUS_AGENT_TOKEN", "PROMETHEUS_PROXY_CERT", "PROMETHEUS_PROXY_AUTHORITY",
	} {
		t.Setenv(name, "")
	}
}

func TestConfigFromEnv(t *testing.T) {
	server := httptest.NewTLSServer(nil) // For its certificate
	server.Close()
	trusted := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: server.Certificate().Raw})
	encoded := base64.StdEncoding.EncodeToString(trusted)
	// As the TLS guide has it, for a field that takes one line
	oneLine := strings.ReplaceAll(strings.TrimSpace(string(trusted)), "\n", `\n`)
	for form, cert := range map[string]string{
		"PEM": string(trusted), "base64": encoded, "wrapped base64": encoded[:76] + "\n " + encoded[76:] + "\n",
		"PEM on one line": oneLine,
		// As docker run --env-file passes on a value that has quotes
		"quoted PEM": `"` + string(trusted) + `"`, "quoted PEM on one line": `"` + oneLine + `"`,
		"quoted PEM on one line, with its last line break": `"` + oneLine + `\n"`,
		"PEM in single quotes":                             "'" + oneLine + "'", "quoted base64": `"` + encoded + "\" \n",
	} {
		t.Run(form, func(t *testing.T) {
			clearEnv(t)
			t.Setenv("PROMETHEUS_PROXY", " one.example.com:50051, two.example.com ,")
			t.Setenv("PROMETHEUS_AGENT_TOKEN", " secret\n")
			t.Setenv("PROMETHEUS_PROXY_CERT", cert)
			config, err := ConfigFromEnv()
			if err != nil {
				t.Fatal(err)
			}
			if got := strings.Join(config.Proxies, "|"); got != "one.example.com:50051|two.example.com" {
				t.Errorf("got the proxies %s", got)
			}
			if config.Token != "secret" {
				t.Errorf("got the token %q", config.Token)
			}
			want := x509.NewCertPool()
			want.AddCert(server.Certificate())
			if config.TLS == nil || !want.Equal(config.TLS.RootCAs) {
				t.Fatal("it doesn't trust the certificate, and that one alone")
			}
			// As the JVM agent's fromEnvironment() has it, the name the docs' certificate is issued to
			if config.TLS.ServerName != "prometheus-proxy" {
				t.Errorf("got the server name %q", config.TLS.ServerName)
			}
			t.Setenv("PROMETHEUS_PROXY_AUTHORITY", "proxy.example.com")
			if config, _ = ConfigFromEnv(); config.TLS.ServerName != "proxy.example.com" {
				t.Errorf("got the server name %q", config.TLS.ServerName)
			}
		})
	}
}

// The first one's BEGIN line came after the quote, so the agent trusted the second alone, and said nothing.
func TestConfigFromEnvTrustsEveryQuotedCertificate(t *testing.T) {
	var certs string
	want := x509.NewCertPool()
	for range 2 {
		cert := newCertificate(t)
		want.AddCert(cert)
		certs += string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: cert.Raw}))
	}
	clearEnv(t)
	t.Setenv("PROMETHEUS_PROXY_CERT", `"`+certs+`"`)
	config, err := ConfigFromEnv()
	if err != nil {
		t.Fatal(err)
	}
	if !want.Equal(config.TLS.RootCAs) {
		t.Error("it doesn't trust both certificates")
	}
}

func newCertificate(t *testing.T) *x509.Certificate {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	template := &x509.Certificate{SerialNumber: big.NewInt(1)}
	der, err := x509.CreateCertificate(rand.Reader, template, template, key.Public(), key)
	if err != nil {
		t.Fatal(err)
	}
	cert, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatal(err)
	}
	return cert
}

func TestConfigFromEnvWithNothingSet(t *testing.T) {
	clearEnv(t)
	t.Setenv("PROMETHEUS_PROXY_AUTHORITY", "names-nothing-without-a-certificate")
	config, err := ConfigFromEnv()
	if err != nil {
		t.Fatal(err)
	}
	if len(config.Proxies) != 0 || config.Token != "" || config.TLS != nil {
		t.Errorf("got %+v, want nothing set", config)
	}
}

func TestConfigFromEnvRefusesACertificateItCannotRead(t *testing.T) {
	clearEnv(t)
	t.Setenv("PROMETHEUS_PROXY_CERT", "not a certificate")
	_, err := ConfigFromEnv()
	if err == nil || !strings.Contains(err.Error(), "PROMETHEUS_PROXY_CERT") {
		t.Fatalf("got %v, want an error naming the variable", err)
	}
	if strings.Contains(err.Error(), "not a certificate") {
		t.Errorf("the error shows the value: %v", err)
	}
}
