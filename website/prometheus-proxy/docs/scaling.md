---
icon: lucide/chart-line
description: >-
  How many agents, paths, and scrapes one proxy was measured carrying, and how to size its heap and CPU for yours.
---

# Scaling & Sizing

In a load test, one proxy with its limits at their defaults carried 1,000 agents and 99,000 paths, each path scraped
every minute. Every scrape succeeded, and 99% were answered within 5 ms. This page gives the numbers behind that, and
how to size a proxy for your own fleet.

!!! note "Measured on one machine"

    The proxy, the agents, and the load generator shared one 18-core machine, with no network between them. Add your own
    network's latency to these times, and use the CPU and heap figures as a starting point to check against your
    [metrics](monitoring.md), not as a guarantee. [How It Was Measured](#how-it-was-measured) has the details.

## What One Proxy Carried

Each scrape returned 100 series, about 2.3 KiB, and every one succeeded, 99% of them within the p99 latency. The heap
held is what a garbage collection left, so the JVM needs more than that ([Heap](#heap)).

| Agents | Paths  | Scraped every | Scrapes a second | p99 latency | Proxy CPU | Proxy heap held |
|:-------|:-------|:--------------|:-----------------|:------------|:----------|:----------------|
| 100    | 1,000  | 15 s          | 67               | 7.0 ms      | 0.2 cores | 25 MiB          |
| 500    | 10,000 | 15 s          | 667              | 2.3 ms      | 0.8 cores | 76 MiB          |
| 10     | 50,000 | 15 s          | 3,333            | 6.6 ms      | 5.5 cores | 273 MiB         |
| 1,000  | 99,000 | 60 s          | 1,650            | 4.1 ms      | 3.9 cores | 475 MiB         |

In those runs each agent read its metrics in-process, as an [embedded agent](embedded-agent.md) can. With agents that
scraped HTTP targets instead, the 500-agent and 1,000-agent fleets' scrapes all succeeded too, 99% of them within about
5 ms, with the proxy using 1.5 and 2.8 cores.

Raising the rate until something gave, the proxy kept up with about **7,500 scrapes a second** with in-process metrics,
in every run, and about **5,000** with HTTP targets. The load generator or the machine gave out first each time, so the
proxy's own ceiling wasn't reached.

## Work Out Your Scrape Rate

CPU follows how many scrapes a second the proxy serves, and heap follows how many paths it holds:

**scrapes a second = paths ÷ scrape interval in seconds**

So 10,000 paths every 15 seconds is 667 scrapes a second, and the same paths every minute is 167. Two Prometheus servers
scraping the same paths double the rate.

## CPU

What the proxy used at each rate, across the runs with in-process metrics and with HTTP targets:

| Scrapes a second | Proxy CPU        |
|:-----------------|:-----------------|
| 67               | 0.2 cores        |
| 667              | 0.8 to 1.5 cores |
| 1,000            | 1.1 to 2.2 cores |
| 2,250            | 2.7 to 4 cores   |
| 5,000            | 3.9 to 5.1 cores |

CPU doesn't rise evenly with the rate: a scrape cost the most at about 2,000 a second, and less on either side of it.
The proxy could use all 18 cores in these runs, and wasn't measured with a CPU limit. If you set one, leave room above
these figures, and watch scrape latency.

## Heap

Two things fill the proxy's heap, the paths it holds and the bodies passing through it.

**Paths.** Each path held about 4.4 KiB, and each agent about 30 to 40 KiB more, with the proxy's
[dashboard](web-dashboard.md) off. The dashboard keeps each path's recent scrapes too, which brings a path to about
6.5 KiB. By default the paths may fill half the max heap, and the proxy refuses new ones past that
([path budgets](configuration/proxy.md#internal-settings)), so give it at least twice what the paths hold:

| Paths        | Max heap (`-Xmx`)  | Container's memory limit          |
|:-------------|:-------------------|:----------------------------------|
| Up to 30,000 | 384 MiB            | 768 MiB, the Helm chart's default |
| Up to 50,000 | 1 GiB              | 2 GiB                             |
| Up to 99,000 | 2 GiB, as measured | 4 GiB                             |

**Bodies.** Large bodies or slow targets can need more heap than the paths do.
[Sizing & Tuning](production.md#sizing-tuning) says how to size it for them.

**The container.** The JVM needs memory beyond its heap. With a 384 MiB heap, the proxy's container settled at 550 to
630 MiB in every load tried, so give the container twice the max heap, as the table does. With less, it can be killed
once the heap has filled (`OOMKilled`, in Kubernetes). The Helm charts give the heap half of `resources.limits.memory`,
with `-XX:MaxRAMPercentage=50.0` in `javaToolOptions`, so there you set only the limit. An agent needs as much beyond
its heap, and its chart does the same. The table's two larger limits follow that rule and weren't measured.

Past 100,000 paths, or 20,000 on one agent, raise the proxy's
[path limits](configuration/proxy.md#internal-settings) as well as its heap.

## Agents

A JVM agent runs one scrape at a time by default, and a [Go](go-agent.md) or [Rust](rust-agent.md) one four. How many an
agent can serve a second depends on how quickly its targets answer:

**scrapes a second = `maxConcurrentClients` ÷ the target's response time in seconds**

With targets that took 100 ms, one agent measured:

| `agent.http.maxConcurrentClients` | Scrapes a second |
|:----------------------------------|:-----------------|
| 1 (the default)                   | about 10         |
| 4                                 | about 38         |
| 16                                | about 150        |

Raise it when an agent's paths ÷ interval comes near its row here, or when `agent_scrape_backlog_size` keeps growing.
For a Go agent, the setting is `MaxConcurrentScrapes`, and for a Rust one `max_concurrent_scrapes`, and each measured
much the same at each row. They have no backlog metric, so go by their paths ÷ interval.

An agent embedded in an app takes little of its CPU. In a separate run, on macOS, 500 agents that read their metrics
in-process served 667 scrapes a second between them. The JVM agents used 0.85 cores in all, the Go agents 0.18,
and the Rust agents 0.17.

!!! note "Many embedded agents in one JVM"

    An agent that scrapes HTTP targets holds a thread, and one more for each login its targets use. One that
    [reads its metrics in-process](embedded-agent.md) doesn't. A JVM with 250 agents scraping HTTP targets ran about 530
    threads, and up to about 800 at the highest rates.

## Large Bodies

| Series in the body | Size    | Gzipped | p99 latency |
|:-------------------|:--------|:--------|:------------|
| 1,000              | 24 KiB  | 5 KiB   | 19 ms       |
| 10,000             | 262 KiB | 50 KiB  | 26 ms       |
| 100,000            | 2.7 MiB | 496 KiB | 101 ms      |

These ran at 20 scrapes a second, from HTTP targets. A body past 5 MiB gzipped or 10 MiB unzipped is refused until you
raise the [content-size limits](configuration/proxy.md#content-size-limits).

## Under Stress

**Too many scrapes.** Offered twice the 1,000 scrapes it will hold in flight, against targets that took a second to
answer, the proxy refused the extra ones at once with a 503. Its `/ping` kept answering within a second, and it was
serving every scrape normally again within 5 seconds of the overload ending.

**Agents restarting.** With 50 of the 1,000 agents restarting every 10 seconds for 10 minutes, each one was serving
its paths again within about half a second. Every scrape of the other agents succeeded, 99% of them within 38 ms.

**Memory over time.** The proxy keeps some buffers to reuse, so its heap stays higher after heavy load than when it
started. Repeating the same load added almost nothing: in a separate test of 648,000 agent restarts in three rounds, the
heap held after the last round was within 0.3 MiB of what it was after the first.

## The Proxy's Own Metrics

The proxy's metrics page grows with your fleet, by about 2.5 KiB for each path scraped: 25 MiB at 10,000 paths, and
245 MiB at 99,000. Most of it is two histograms with a `path` label, `proxy_scrape_request_latency_seconds` and
`proxy_scrape_response_bytes`.

With thousands of paths, scrape the proxy's metrics less often, or have Prometheus ask only for the families you use:

```yaml
scrape_configs:
  - job_name: prometheus-proxy
    params:
      name[]:
        - proxy_agent_map_size
        - proxy_path_map_size
        - proxy_scrape_requests_total
        - proxy_cumulative_agent_backlog_size
        - jvm_memory_used_bytes
        - process_cpu_seconds_total
    static_configs:
      - targets: ["proxy-host.example.com:8082"]
```

Leaving the two histograms out also leaves the [Grafana dashboard's](grafana.md) latency and size panels, and the
alerts on latency, without data.

## How It Was Measured

The numbers come from the load tests in the repository, run in December 2026.

- **Machine:** a Linux virtual machine (Docker Desktop) on an Apple Silicon Mac, not a server, with 18 cores, 31 GiB,
  and JDK 25.
- **What ran:** the released form of the proxy, its JAR, in a process of its own. The agents were real ones, up to 250
  to a JVM.
- **Settings:** every proxy limit at its default. TLS, agent tokens, and the dashboard were off, so allow for what those
  add.
- **Repeats:** the 1,000-agent run with in-process metrics was done twice, and this page gives the worse figure of the
  two. The others were done once.
- **Heap:** 512 MiB for the 100-agent run, 1 GiB for the 500-agent runs and the 50,000 paths, and 2 GiB for the
  1,000-agent runs.
- **Load:** scrapes started on a fixed schedule, whether or not earlier ones had finished, and each was timed from when
  it was due. Every body was checked to be the right path's.

To run them on your own machine, clone the repository and run:

```bash
make load-tests LOAD_PROFILE=small
```

It takes about 15 minutes and writes a report to `build/reports/load/`. The
[testing guide](https://github.com/pambrose/prometheus-proxy/blob/master/docs/TESTING.md) describes the other sizes and
what each test checks.

## Next Steps

- [Running in Production](production.md): the rest of what a production proxy needs, and its tuning settings
- [Monitoring](monitoring.md): the metrics to check these figures against
- [Proxy Configuration](configuration/proxy.md#internal-settings): every limit named here
