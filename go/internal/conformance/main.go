// Command conformance is the program AgentConformanceTest runs the Go agent in, against a real proxy. The Conformance
// Suite section of docs/AGENT_PROTOCOL.md gives its arguments and environment.
package main

import (
	"context"
	"crypto/tls"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"os/signal"
	"slices"
	"strings"
	"syscall"
	"time"

	"github.com/pambrose/prometheus-proxy/go/agent"
)

// How long the slow path takes, longer than any scrape waits.
const slowCollect = 2 * time.Minute

const protobufFormat = "application/vnd.google.protobuf; proto=io.prometheus.client.MetricFamily; encoding=delimited"

func main() {
	if err := run(); err != nil {
		log.Fatal(err)
	}
}

func run() error {
	config, err := agent.ConfigFromEnv()
	if err != nil {
		return err
	}
	labels := map[string]string{}
	serve := func(path string, handler http.HandlerFunc) {
		config.Paths = append(config.Paths, agent.Path{Path: path, Handler: handler, Labels: labels})
	}
	flag.StringVar(&config.Name, "name", "", "the agent's `name`")
	flag.BoolVar(&config.Consolidated, "consolidated", false, "share the paths")
	flag.BoolVar(&config.TransportFilterDisabled, "transport-filter-disabled", false,
		"connect to a proxy with its transport filter disabled")
	clientCert := flag.String("client-cert", "", "the `file` of the certificate to present")
	clientKey := flag.String("client-key", "", "the `file` of its key")
	pair("label", "give every path the label `name=value`", func(name, value string) error {
		labels[name] = value
		return nil
	})
	pair("path", "serve a file's bytes at a path, `path=file`", func(path, file string) error {
		body, err := os.ReadFile(file)
		serve(path, func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write(body) })
		return err
	})
	pair("protobuf", "serve a file's bytes at a path as protobuf, `path=file`", func(path, file string) error {
		body, err := os.ReadFile(file)
		serve(path, func(w http.ResponseWriter, r *http.Request) {
			if strings.Contains(r.Header.Get("Accept"), "application/vnd.google.protobuf") {
				w.Header().Set("Content-Type", protobufFormat)
				_, _ = w.Write(body)
			}
		})
		return err
	})
	path := func(name, usage string, handler http.HandlerFunc) {
		flag.Func(name, usage, func(path string) error {
			serve(path, handler)
			return nil
		})
	}
	// It ignores its request's context, as a collector that can't be stopped does
	path("slow", "serve a `path` that takes two minutes to collect", func(w http.ResponseWriter, _ *http.Request) {
		time.Sleep(slowCollect)
		_, _ = io.WriteString(w, "slow_metric 1\n")
	})
	path("failing", "serve a `path` that can't be collected", func(http.ResponseWriter, *http.Request) {
		panic(errors.New("the metrics can't be collected"))
	})
	path("echo", "serve what a scrape asked for at a `path`", echo)
	flag.Parse()

	if *clientCert != "" {
		certificate, err := tls.LoadX509KeyPair(*clientCert, *clientKey)
		if err != nil {
			return err
		}
		if config.TLS == nil {
			return errors.New("a client certificate needs a proxy's certificate to trust, in PROMETHEUS_PROXY_CERT")
		}
		config.TLS.Certificates = []tls.Certificate{certificate}
	}
	a, err := agent.New(config)
	if err != nil {
		return err
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, os.Interrupt)
	defer stop()
	return a.Run(ctx)
}

// pair defines a flag that can be repeated, whose value is a name and what it stands for.
func pair(flagName, usage string, set func(name, value string) error) {
	flag.Func(flagName, usage, func(given string) error {
		name, value, ok := strings.Cut(given, "=")
		if !ok {
			return errors.New("it has no '='")
		}
		return set(name, value)
	})
}

func echo(w http.ResponseWriter, r *http.Request) {
	escape := strings.NewReplacer(`\`, `\\`, `"`, `\"`, "\n", `\n`)
	names := slices.Sorted(slices.Values(r.URL.Query()["name[]"]))
	_, _ = fmt.Fprintf(w, "conformance_request{accept=\"%s\",names=\"%s\"} 1\n",
		escape.Replace(r.Header.Get("Accept")), escape.Replace(strings.Join(names, ",")))
}
