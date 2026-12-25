//go:build unix

// Command loadfarm is the program the load harness runs the Go agent in (make load-tests LOAD_AGENT=go): many agents in
// one process, all connecting to the proxy its argument names, which it starts and stops as the commands on its stdin
// say. It takes the place of the JVM's farm, AgentFarm.kt, and speaks its protocol, FarmCommand.kt's. The files in
// testdata, which both sides' tests read, hold the two to the same commands, replies, and scrape bodies.
package main

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"os"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/pambrose/prometheus-proxy/go/agent"
)

const (
	replyPrefix = "LOADFARM"
	// How many agents start or stop at once, as in the JVM's farm.
	lifecycleAtOnce = 16
	// How often the goroutines are counted, how many counts in a row have to agree, and the longest to wait for that.
	settlePoll    = 50 * time.Millisecond
	settledCounts = 10
	settleTimeout = 5 * time.Second
)

func main() {
	if len(os.Args) != 2 {
		fmt.Fprintln(os.Stderr, "usage: loadfarm <proxy host:port>")
		os.Exit(2)
	}
	log := slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelWarn}))
	if err := newFarm(os.Args[1], log).serve(os.Stdin, os.Stdout); err != nil {
		log.Error("The farm can't read its commands", "error", err)
		os.Exit(1)
	}
}

// command is one line of the farm's input.
type command struct {
	verb   string
	agents []int // Those a stop or a restart names
	start  block
	delay  time.Duration
}

// block is the agents a start command starts: count of them from first, each serving the same number of paths, of the
// same number of series, and running concurrency scrapes at once.
type block struct{ first, count, paths, series, concurrency int }

func parseCommand(line string) (command, error) {
	words := strings.Fields(line)
	c := command{verb: words[0]}
	args := words[1:]
	var err error
	switch c.verb {
	case "start":
		c.start, err = parseBlock(args)
	case "stop", "restart":
		if len(args) == 0 {
			return c, errors.New("no agents given")
		}
		c.agents, err = counts(args)
	case "delay":
		millis, problem := counts(args)
		if problem != nil || len(millis) != 1 {
			return c, errors.New("delay takes millis")
		}
		c.delay = time.Duration(millis[0]) * time.Millisecond
	case "cpu", "held", "stopall", "quit":
	default:
		err = fmt.Errorf("unknown command: %s", line)
	}
	return c, err
}

func parseBlock(args []string) (block, error) {
	if len(args) != 6 {
		return block{}, errors.New("start takes 6 arguments")
	}
	if args[5] != "source" {
		return block{}, fmt.Errorf("a Go agent's paths are in-process sources, not %s", args[5])
	}
	n, err := counts(args[:5])
	if err != nil {
		return block{}, err
	}
	return block{first: n[0], count: n[1], paths: n[2], series: n[3], concurrency: n[4]}, nil
}

func counts(words []string) ([]int, error) {
	numbers := make([]int, len(words))
	for i, word := range words {
		n, err := strconv.Atoi(word)
		if err != nil || n < 0 {
			return nil, fmt.Errorf("not a count: %s", word)
		}
		numbers[i] = n
	}
	return numbers, nil
}

// reply returns the line that answers a command: with detail, if it has any, or why the command failed.
func reply(verb, detail string, err error) string {
	outcome := "ok"
	if err != nil {
		outcome, detail = "err", strings.ReplaceAll(err.Error(), "\n", " ")
	}
	return strings.TrimSuffix(strings.Join([]string{replyPrefix, outcome, verb, detail}, " "), " ")
}

// farm is the agents running in this process.
type farm struct {
	proxy string
	log   *slog.Logger
	delay atomic.Int64 // How long each handler waits before it answers, a time.Duration

	mu      sync.Mutex
	agents  map[int]*running
	fillers map[int][]byte
}

// running is an agent, and the block it started in, so a restart starts it again the same way.
type running struct {
	started block
	cancel  context.CancelFunc
	ended   chan struct{} // Closed once Run has returned
}

func newFarm(proxy string, log *slog.Logger) *farm {
	return &farm{proxy: proxy, log: log, agents: map[int]*running{}, fillers: map[int][]byte{}}
}

// serve answers the commands of in, one at a time, until quit or the end of them, which is how the farm learns that the
// harness has gone. Either way it leaves no agent running.
func (f *farm) serve(in io.Reader, out io.Writer) error {
	defer f.stopAll()
	_, _ = fmt.Fprintln(out, reply("ready", "", nil))
	commands := bufio.NewScanner(in)
	for commands.Scan() {
		line := strings.TrimSpace(commands.Text())
		if line == "" {
			continue
		}
		detail := ""
		c, err := parseCommand(line)
		if err == nil {
			detail, err = f.do(c)
		}
		_, _ = fmt.Fprintln(out, reply(c.verb, detail, err))
		if err == nil && c.verb == "quit" {
			break
		}
	}
	return commands.Err()
}

// do does what a command says, and returns what its reply carries.
func (f *farm) do(c command) (detail string, err error) {
	switch c.verb {
	case "start":
		return "", atOnce(c.start.agents(), func(index int) error { return f.start(index, c.start) })
	case "stop":
		return "", atOnce(c.agents, func(index int) error {
			f.stop(index)
			return nil
		})
	case "restart":
		return "", atOnce(c.agents, f.restart)
	case "delay":
		f.delay.Store(int64(c.delay))
	case "cpu":
		return cpuTime()
	case "held":
		return held(), nil
	case "stopall", "quit":
		f.stopAll()
	}
	return "", nil
}

func (b block) agents() []int {
	indexes := make([]int, b.count)
	for i := range indexes {
		indexes[i] = b.first + i
	}
	return indexes
}

// start runs an agent, and doesn't wait for it to connect.
func (f *farm) start(index int, b block) error {
	paths := make([]agent.Path, b.paths)
	for p := range paths {
		paths[p] = agent.Path{Path: pathName(index, p), Handler: f.handler(b.series, index, p)}
	}
	a, err := agent.New(agent.Config{
		Name:                 agentName(index),
		Proxies:              []string{f.proxy},
		Paths:                paths,
		MaxConcurrentScrapes: b.concurrency,
		Logger:               f.log,
	})
	if err != nil {
		return err
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.agents[index] != nil {
		return fmt.Errorf("agent %d is already running", index)
	}
	ctx, cancel := context.WithCancel(context.Background())
	r := &running{started: b, cancel: cancel, ended: make(chan struct{})}
	f.agents[index] = r
	go func() {
		defer close(r.ended)
		// It fails only when the agent is already running
		_ = a.Run(ctx)
	}()
	return nil
}

// stop stops an agent, if it's running, as a program does, and returns what it was once it has ended.
func (f *farm) stop(index int) *running {
	f.mu.Lock()
	r := f.agents[index]
	delete(f.agents, index)
	f.mu.Unlock()
	if r != nil {
		r.cancel()
		<-r.ended
	}
	return r
}

func (f *farm) restart(index int) error {
	r := f.stop(index)
	if r == nil {
		return fmt.Errorf("agent %d isn't running", index)
	}
	return f.start(index, r.started)
}

func (f *farm) stopAll() {
	f.mu.Lock()
	indexes := make([]int, 0, len(f.agents))
	for index := range f.agents {
		indexes = append(indexes, index)
	}
	f.mu.Unlock()
	_ = atOnce(indexes, func(index int) error {
		f.stop(index)
		return nil
	})
}

func (f *farm) running() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return len(f.agents)
}

// atOnce runs action for each agent, several at a time, and returns the first failure once all have ended.
func atOnce(agents []int, action func(index int) error) error {
	slots := make(chan struct{}, lifecycleAtOnce)
	failures := make([]error, len(agents))
	var tasks sync.WaitGroup
	for i, index := range agents {
		slots <- struct{}{}
		tasks.Go(func() {
			defer func() { <-slots }()
			failures[i] = action(index)
		})
	}
	tasks.Wait()
	failures = slices.DeleteFunc(failures, func(err error) bool { return err == nil })
	if len(failures) == 0 {
		return nil
	}
	return fmt.Errorf("%d of %d failed; first: %w", len(failures), len(agents), failures[0])
}

func agentName(index int) string { return fmt.Sprintf("load-agent-%d", index) }

func pathName(index, path int) string { return fmt.Sprintf("load_a%d_p%d", index, path) }

// handler answers a path's scrapes with the filler every path of its size has, then the line only this path has, which
// the harness looks for. It waits out the farm's delay first, unless its scrape ends before.
func (f *farm) handler(series, index, path int) http.Handler {
	filler := f.filler(series)
	sentinel := fmt.Appendf(nil, "load_sentinel{agent=\"%d\",path=\"%d\"} 1\n", index, path)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if delay := time.Duration(f.delay.Load()); delay > 0 {
			select {
			case <-time.After(delay):
			case <-r.Context().Done():
				return
			}
		}
		_, _ = w.Write(filler)
		_, _ = w.Write(sentinel)
	})
}

// filler returns the series that come before a path's own, which every path with the same number of them shares.
func (f *farm) filler(series int) []byte {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.fillers[series] == nil {
		var text []byte
		if series > 0 {
			text = append(text, "# TYPE load_filler gauge\n"...)
		}
		for i := range series {
			text = fmt.Appendf(text, "load_filler{s=\"%d\"} %d\n", i, i)
		}
		f.fillers[series] = append(text, "# TYPE load_sentinel gauge\n"...)
	}
	return f.fillers[series]
}

// cpuTime returns the CPU time this process has used, in nanoseconds.
func cpuTime() (string, error) {
	var usage syscall.Rusage
	if err := syscall.Getrusage(syscall.RUSAGE_SELF, &usage); err != nil {
		return "", err
	}
	return strconv.FormatInt(usage.Utime.Nano()+usage.Stime.Nano(), 10), nil
}

// held returns how many goroutines this process has, once that has settled, and the bytes its heap holds.
func held() string {
	goroutines := settledGoroutines()
	// What a sync.Pool holds, such as the agent's gzip writers of about a megabyte each, goes only at the second
	runtime.GC()
	runtime.GC()
	var memory runtime.MemStats
	runtime.ReadMemStats(&memory)
	return fmt.Sprintf("%d %d", goroutines, memory.HeapAlloc)
}

// settledGoroutines counts the goroutines once those of connections that have just closed have ended.
func settledGoroutines() int {
	count, same := runtime.NumGoroutine(), 1
	for deadline := time.Now().Add(settleTimeout); same < settledCounts && time.Now().Before(deadline); {
		time.Sleep(settlePoll)
		if now := runtime.NumGoroutine(); now == count {
			same++
		} else {
			count, same = now, 1
		}
	}
	return count
}
