package docs

import (
	"context"
	"os"
	"strings"
	"testing"

	"github.com/prometheus/client_golang/prometheus"

	"github.com/pambrose/prometheus-proxy/go/agent"
)

// The docs site takes its code from this package as it builds. The READMEs and the agent's package comment can't, so
// each holds a copy of quick.go's, which has to be the code that compiles.
func TestTheCopiesOfTheQuickExampleAreTheOneThatCompiles(t *testing.T) {
	quick := section(t, "quick.go", "quick")
	for file, linePrefix := range map[string]string{
		"../../README.md":      "",
		"../../../README.md":   "",
		"../../agent/agent.go": "//	",
	} {
		var copied strings.Builder
		for line := range strings.Lines(quick) {
			copied.WriteString(linePrefix + line)
		}
		if !strings.Contains(read(t, file), copied.String()) {
			t.Errorf("%s doesn't have quick.go's section as it is:\n%s", file, copied.String())
		}
	}
}

// Without the go/agent, go get adds the module but not its dependencies' checksums, and the program doesn't build.
func TestTheDocsGetThePackageRatherThanTheModule(t *testing.T) {
	const command = "go get github.com/pambrose/prometheus-proxy/go"
	for _, file := range []string{
		"../../README.md", "../../../README.md", "../../../llms.txt",
		"../../../website/prometheus-proxy/docs/go-agent.md",
	} {
		text := read(t, file)
		if strings.Count(text, command) == 0 || strings.Count(text, command) != strings.Count(text, command+"/agent\n") {
			t.Errorf("%s should give the command as %s/agent, wherever it has it", file, command)
		}
	}
}

// An agent refuses settings that can't work, and main ends the program then, which fails the test.
func TestTheExamplesStartTheirAgents(t *testing.T) {
	t.Setenv("PROMETHEUS_PROXY", "localhost:1")
	main()

	ctx, cancel := context.WithCancel(t.Context())
	quick(ctx)
	startAgent(ctx, agent.Config{Proxies: []string{"localhost:1"}, Paths: paths(prometheus.NewRegistry())})
	startAgent(ctx, agent.Config{})
	cancel()
}

// section returns the lines between the markers of a section of file, as the docs site takes them, without the indent
// of the first.
func section(t *testing.T, file, name string) string {
	t.Helper()
	_, rest, found := strings.Cut(read(t, file), "--8<-- [start:"+name+"]\n")
	lines, _, ended := strings.Cut(rest, "// --8<-- [end:"+name+"]")
	if !found || !ended {
		t.Fatalf("%s has no section %s", file, name)
	}
	lines = strings.TrimRight(lines, "\t")
	indent := lines[:len(lines)-len(strings.TrimLeft(lines, "\t"))]
	var section strings.Builder
	for line := range strings.Lines(lines) {
		section.WriteString(strings.TrimPrefix(line, indent))
	}
	return section.String()
}

func read(t *testing.T, file string) string {
	t.Helper()
	text, err := os.ReadFile(file)
	if err != nil {
		t.Fatal(err)
	}
	return string(text)
}
