---
icon: lucide/layers
---

# Architecture

Prometheus Proxy is two services, a proxy outside the firewall and an agent inside it, joined by a gRPC connection the
agent opens. This page covers what each one does, how a scrape travels between them, and what happens to a payload on
the way: filtering, compression, and chunking. Read it before you deploy or tune the two, to know which side each
setting acts on, and which side to look at when a scrape fails.

## Components

### Proxy

The proxy runs outside the firewall, beside the Prometheus server. It serves the paths Prometheus scrapes over HTTP and
accepts the agents' persistent gRPC connections, on ports 8080 and 50051 by default. It can also serve a
[service discovery](service-discovery.md) endpoint, so Prometheus finds the paths on its own, and admin and metrics
endpoints, for health checks and its operational metrics.

### Agent

The agent runs inside the firewall, beside the services it monitors, or inside a [JVM app](embedded-agent.md) or a
[Go](go-agent.md) or [Rust](rust-agent.md) program. It opens an *outbound* gRPC connection to the proxy and keeps it open, registers its
configured paths with the proxy, and gets each path's metrics when the proxy asks, on Prometheus's behalf: it scrapes
the path's metrics endpoint, or, embedded, reads the app's metrics registry
[in-process](embedded-agent.md#metrics-served-in-process), so the app needs no `/metrics` endpoint. While the connection
is quiet, it sends heartbeats to keep it alive.

## Request Flow

``` mermaid
%%{init: {'sequence': {'actorMargin': 16, 'width': 130, 'wrap': true}}}%%
sequenceDiagram
    accTitle: Request flow
    accDescr {
      Prometheus and the proxy are outside the firewall; the agent and the app it scrapes are inside. The agent
      connects out to the proxy's gRPC port when it starts, registers itself, and registers the path /app_metrics.
      When Prometheus scrapes /app_metrics on the proxy's port 8080, the proxy looks up the agent for the path and
      sends it a scrape request over the stream. The agent fetches /metrics from the app on port 9100 and sends the
      response back over the stream, and the proxy returns it to Prometheus.
    }
    %% The firewall runs between the two boxes, as between the flowcharts' zones: every arrow across it travels on
    %% the connection the agent opened from inside. The inside box's color, orange, marks it as the firewall's, which
    %% javascripts/diagrams.js outlines in the accent, as the flowcharts' firewall class does; it fills no box.
    box Outside Firewall
      participant P as Prometheus
      participant Proxy as Proxy :8080
      participant gRPC as Proxy gRPC :50051
    end
    box orange Inside Firewall
      participant Agent as Agent
      participant App as App :9100/metrics
    end

    Note over Agent, gRPC: Agent connects on startup (outbound)
    Agent->>gRPC: connectAgent()
    Agent->>gRPC: registerAgent()
    Agent->>gRPC: registerPath<br/>("/app_metrics")

    Note over P, Proxy: Prometheus scrapes as normal
    P->>Proxy: GET /app_metrics
    Proxy->>gRPC: Lookup agent for path
    gRPC->>Agent: ScrapeRequest (via stream)
    Agent->>App: GET /metrics
    App-->>Agent: Metrics response
    Agent-->>gRPC: ScrapeResponse (via stream)
    gRPC-->>Proxy: Route response
    Proxy-->>P: Return metrics
```

An embedded agent that reads the app's registry in-process skips the `GET /metrics`: it reads the registry when the
scrape request comes, and sends the response back over the stream the same way.

## gRPC Protocol

The proxy and the agent talk over gRPC, in both directions, with the service `proxy_service.proto` defines. Its main
calls:

| RPC                            | Type             | Description                                      |
|:-------------------------------|:-----------------|:-------------------------------------------------|
| `connectAgent`                 | Unary            | Agent announces its presence                     |
| `registerAgent`                | Unary            | Register agent identity and metadata             |
| `registerPath`                 | Unary            | Register a scrape path with optional labels      |
| `unregisterPath`               | Unary            | Remove a previously registered path              |
| `readRequestsFromProxy`        | Server-streaming | Proxy sends scrape requests to agent             |
| `writeResponsesToProxy`        | Client-streaming | Agent sends scrape responses back                |
| `writeChunkedResponsesToProxy` | Client-streaming | Agent sends chunked responses for large payloads |
| `sendHeartBeat`                | Unary            | Keep-alive during periods of inactivity          |
| `readPathNoticesFromProxy`     | Server-streaming | Proxy tells agent another agent took its path, or that the path is free again |

## Chunking

The agent splits a large response into chunks, to stay within gRPC's message size limits.

- It chunks a response once its gzipped size reaches `chunkContentSizeKbs` (32 KB by default). A response too small to
  gzip is never chunked.
- It sends a chunked response as `ChunkedScrapeResponse` messages:
    - A **header** with the response's metadata: its status, content type, and URL.
    - One or more **chunks** of its bytes, each with a CRC32 checksum.
    - A **summary** with the total byte count and a final checksum.
- The proxy puts the chunks back together and checks them against the checksums before it answers Prometheus.

Configure the chunk threshold:

```hocon
agent.chunkContentSizeKbs = 64   // Larger chunks for big payloads
```

## Compression

The agent gzips a response larger than `minGzipSizeBytes` (512 bytes by default) before it sends it over gRPC, which
saves bandwidth between the agent and the proxy.

```hocon
agent.minGzipSizeBytes = 256     // Compress more aggressively
```

## Metric Filtering

Chunking and compression both manage the *size* of a payload; neither reduces the content itself. An optional per-path
filter drops whole metric families at the agent, so unwanted series never cross the network boundary at all, which
cuts bandwidth, and Prometheus's cardinality, at the source.

Filtering runs between the scrape and the gzip decision, so the three mechanisms compose in pipeline
order:

```
scrape target -> filter -> gzip (minGzipSizeBytes) -> chunk (chunkContentSizeKbs) -> gRPC
```

Because the filter runs first, gzip and chunking both see the already-reduced payload. The
`maxContentLengthMBytes` guard is the deliberate exception: it applies to the raw response, so
filtering can never be a way around that limit.

Filtering is off by default and configured per path. See
[Metric Filtering](configuration/agent.md#metric-filtering) for the rules and configuration.

## Heartbeat

While its gRPC connection is quiet, the agent sends heartbeats over it, so load balancers and firewalls don't close it
as idle. A reverse proxy
such as nginx can still close a quiet stream on the connection, so each stream also sends a keepalive
after `proxy.internal.streamKeepAliveSecs` (default: 30s) without a message, once the agent and the
proxy have both said at registration that they take them.

```hocon
agent.internal {
  heartbeatEnabled = true
  heartbeatCheckPauseMillis = 500
  heartbeatMaxInactivitySecs = 5   // Send heartbeat after 5s of inactivity
}
```

## Connection Lifecycle

1. **Startup**: the agent reads its configuration and starts its services.
2. **Connection**: it opens an outbound gRPC connection to the proxy.
3. **Registration**: it registers itself and its configured paths. A path refused because a live agent holds it is
   retried while the agent stays connected, first after `agent.internal.rejectedPathRetrySecs` for a static path, or
   `agent.discovery.reconcileIntervalSecs` for a discovered one, and then on a backoff that doubles up to
   `agent.internal.rejectedPathRetryMaxSecs`. The proxy tells the agent once no agent holds the path any more, and the
   agent then asks for it at once. An agent of another identity than the one that held it, or of the other mode,
   [consolidated](glossary.md#consolidated-mode) or not, is told only once the path has been free for
   `proxy.internal.freedPathNoticeDelaySecs` (30 seconds by default), so an agent that restarts gets its path back. If
   several agents were waiting, the first to ask gets it, and the others go on waiting, unless they're consolidated. A
   consolidated agent waiting for a path is also told once another of its identity has registered it, and joins it. The
   proxy tells only one agent of each identity other than the holder's, the first it refused. Any other asks again at
   its next try, and then joins the first on the path, or, if they aren't consolidated, takes the path from it.
4. **Operation**: it serves the proxy's scrape requests and sends heartbeats.
5. **Reconnection**: when its connection drops, it reconnects by itself, trying at most once every
   `agent.internal.reconnectPauseSecs` (3 seconds by default).
6. **Shutdown**: it closes its connections and releases what it holds.

## Stale Agent Cleanup

The proxy runs a background service that evicts agents that have been inactive for too long:

```hocon
proxy.internal {
  staleAgentCheckEnabled = true
  maxAgentInactivitySecs = 60       // Evict after 60s of inactivity
  staleAgentCheckPauseSecs = 10     // Check every 10s
}
```

## Consolidated Mode

By default, each path is owned by a single agent. In **consolidated mode**, several agents serve one path, and the
proxy merges their answers to each scrape. [Consolidated Mode](advanced.md#consolidated-mode) explains it.
