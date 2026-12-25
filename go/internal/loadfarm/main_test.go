//go:build unix

package main

import (
	"context"
	"errors"
	"log/slog"
	"net/http/httptest"
	"os"
	"reflect"
	"strconv"
	"strings"
	"testing"
	"testing/synctest"
	"time"
)

// Nothing listens there, so the agents never connect, and keep trying for as long as they run.
const noProxy = "127.0.0.1:1"

func newTestFarm() *farm { return newFarm(noProxy, slog.New(slog.DiscardHandler)) }

// lines returns the lines of a file the harness's own tests read too, so the two sides can't come apart.
func lines(t *testing.T, name string) []string {
	t.Helper()
	return strings.Split(strings.TrimSuffix(contents(t, name), "\n"), "\n")
}

func contents(t *testing.T, name string) string {
	t.Helper()
	text, err := os.ReadFile("testdata/" + name)
	if err != nil {
		t.Fatal(err)
	}
	return string(text)
}

func wantError(t *testing.T, err error, part string) {
	t.Helper()
	if err == nil || !strings.Contains(err.Error(), part) {
		t.Errorf("got the error %v, want one with %q", err, part)
	}
}

func TestParsesEveryCommand(t *testing.T) {
	want := []command{
		{verb: "start", start: block{first: 10, count: 5, paths: 20, series: 100, concurrency: 4}},
		{verb: "stop", agents: []int{3, 1, 2}},
		{verb: "restart", agents: []int{7}},
		{verb: "delay", delay: time.Second},
		{verb: "cpu"},
		{verb: "held"},
		{verb: "stopall"},
		{verb: "quit"},
	}
	given := lines(t, "commands.txt")
	if len(given) != len(want) {
		t.Fatalf("commands.txt has %d commands, want %d", len(given), len(want))
	}
	for i, line := range given {
		if got, err := parseCommand(line); err != nil || !reflect.DeepEqual(got, want[i]) {
			t.Errorf("%q: got %+v, %v, want %+v", line, got, err, want[i])
		}
	}
}

func TestRefusesAMalformedCommand(t *testing.T) {
	for line, why := range map[string]string{
		"launch 1":                "unknown command",
		"start 0 1 2 3 source":    "6 arguments",
		"start 0 1 1 1 1 http":    "in-process",
		"start 0 -1 1 1 1 source": "not a count",
		"stop":                    "no agents",
		"restart x":               "not a count",
		"delay":                   "millis",
		"delay -5":                "millis",
	} {
		t.Run(line, func(t *testing.T) {
			_, err := parseCommand(line)
			wantError(t, err, why)
		})
	}
}

func TestRepliesAreTheHarnesss(t *testing.T) {
	got := []string{
		reply("ready", "", nil),
		reply("start", "", nil),
		reply("cpu", "2500000000", nil),
		reply("held", "12 3456", nil),
		reply("restart", "", errors.New("agent 9\nisn't running")),
	}
	if want := lines(t, "replies.txt"); !reflect.DeepEqual(got, want) {
		t.Errorf("got %q, want %q", got, want)
	}
}

func scrape(ctx context.Context, f *farm, series, agent, path int) string {
	answer := httptest.NewRecorder()
	f.handler(series, agent, path).ServeHTTP(answer, httptest.NewRequestWithContext(ctx, "GET", "/", nil))
	return answer.Body.String()
}

func TestHandlerServesItsPathsBody(t *testing.T) {
	want := contents(t, "body.txt")
	if got := scrape(t.Context(), newTestFarm(), 3, 7, 2); got != want {
		t.Errorf("got %q, want %q", got, want)
	}
	sentinel := want[strings.Index(want, "# TYPE load_sentinel"):]
	if got := scrape(t.Context(), newTestFarm(), 0, 7, 2); got != sentinel {
		t.Errorf("with no filler: got %q, want %q", got, sentinel)
	}
}

func TestNamesAreTheHarnesss(t *testing.T) {
	if name := agentName(12); name != "load-agent-12" {
		t.Errorf("the agent's name is %q", name)
	}
	if name := pathName(1, 23); name != "load_a1_p23" {
		t.Errorf("the path's name is %q", name)
	}
}

func TestHandlerWaitsOutTheDelay(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		f := newTestFarm()
		if _, err := f.do(command{verb: "delay", delay: 50 * time.Millisecond}); err != nil {
			t.Fatal(err)
		}
		started := time.Now()
		if body := scrape(t.Context(), f, 0, 7, 2); body == "" {
			t.Error("it answered nothing")
		}
		if took := time.Since(started); took != 50*time.Millisecond {
			t.Errorf("it took %v", took)
		}
	})
}

// A handler still waiting when its scrape has timed out would have its path refused until it returned.
func TestHandlerStopsWithItsScrape(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		f := newTestFarm()
		if _, err := f.do(command{verb: "delay", delay: time.Minute}); err != nil {
			t.Fatal(err)
		}
		ctx, cancel := context.WithTimeout(t.Context(), time.Second)
		defer cancel()
		started := time.Now()
		if body := scrape(ctx, f, 0, 7, 2); body != "" {
			t.Errorf("it answered %q", body)
		}
		if took := time.Since(started); took != time.Second {
			t.Errorf("it took %v", took)
		}
	})
}

func do(t *testing.T, f *farm, line string) (string, error) {
	t.Helper()
	c, err := parseCommand(line)
	if err != nil {
		t.Fatal(err)
	}
	return f.do(c)
}

func TestStartsStopsAndRestartsAgents(t *testing.T) {
	f := newTestFarm()
	defer f.stopAll()
	for _, step := range []struct {
		line, problem string
		running       int
	}{
		{"start 0 5 2 1 1 source", "", 5},
		{"start 4 2 2 1 1 source", "agent 4 is already running", 6},
		{"restart 2", "", 6},
		{"restart 9", "agent 9 isn't running", 6},
		{"stop 9", "", 6},
		{"stop 0 1", "", 4},
		{"restart 0", "agent 0 isn't running", 4},
		{"stopall", "", 0},
	} {
		_, err := do(t, f, step.line)
		if step.problem != "" {
			wantError(t, err, step.problem)
		} else if err != nil {
			t.Errorf("%s: %v", step.line, err)
		}
		if n := len(f.agents); n != step.running {
			t.Errorf("%s: %d agents run, want %d", step.line, n, step.running)
		}
	}
}

func TestHoldsNothingOnceItsAgentsStop(t *testing.T) {
	f := newTestFarm()
	goroutines := func() int {
		t.Helper()
		detail, err := do(t, f, "held")
		if err != nil {
			t.Fatal(err)
		}
		count, heap, _ := strings.Cut(detail, " ")
		if bytes, err := strconv.ParseInt(heap, 10, 64); err != nil || bytes <= 0 {
			t.Errorf("the heap is %q", heap)
		}
		n, err := strconv.Atoi(count)
		if err != nil {
			t.Fatal(err)
		}
		return n
	}
	before := goroutines()
	if _, err := do(t, f, "start 0 20 3 10 2 source"); err != nil {
		t.Fatal(err)
	}
	if with := goroutines(); with < before+20 {
		t.Errorf("%d goroutines with 20 agents running, %d before", with, before)
	}
	if _, err := do(t, f, "stopall"); err != nil {
		t.Fatal(err)
	}
	if after := goroutines(); after != before {
		t.Errorf("%d goroutines once the agents stopped, %d before", after, before)
	}
}

func TestServesUntilQuit(t *testing.T) {
	var out strings.Builder
	f := newTestFarm()
	commands := "delay 0\n\ncpu\nstop 5\nrestart 5\nlaunch\nstart 0 2 1 0 1 source\nquit\ncpu\n"
	if err := f.serve(strings.NewReader(commands), &out); err != nil {
		t.Fatal(err)
	}
	replies := strings.Split(strings.TrimSuffix(out.String(), "\n"), "\n")
	want := []string{
		"LOADFARM ok ready", "LOADFARM ok delay", "LOADFARM ok cpu ", "LOADFARM ok stop", "LOADFARM err restart ",
		"LOADFARM err launch unknown command", "LOADFARM ok start", "LOADFARM ok quit",
	}
	if len(replies) != len(want) {
		t.Fatalf("got %q, want %d replies", replies, len(want))
	}
	for i, start := range want {
		if !strings.HasPrefix(replies[i], start) {
			t.Errorf("got %q, want it to start with %q", replies[i], start)
		}
	}
	if n, err := strconv.ParseInt(strings.TrimPrefix(replies[2], want[2]), 10, 64); err != nil || n <= 0 {
		t.Errorf("the CPU time is %q", replies[2])
	}
	if n := len(f.agents); n != 0 {
		t.Errorf("%d agents run after quit", n)
	}
}

func TestStopsItsAgentsWhenItsInputEnds(t *testing.T) {
	f := newTestFarm()
	if err := f.serve(strings.NewReader("start 0 3 1 0 1 source\n"), &strings.Builder{}); err != nil {
		t.Fatal(err)
	}
	if n := len(f.agents); n != 0 {
		t.Errorf("%d agents run after the input ended", n)
	}
}
