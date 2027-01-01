# Agent Protocol

What an agent must do to work with the proxy, for anyone writing one in another language. The messages are in
[`proxy_service.proto`](../src/main/proto/proxy_service.proto), whose comments describe each field. This document covers
what the proto leaves out: the order of the calls, the headers, the rules for a result's bytes, and what to do when
something fails.

[The conformance suite](#the-conformance-suite) runs these rules against a real proxy. The JVM agent is the reference
implementation, and its settings are in [`config/config.conf`](../config/config.conf). [The Go agent](../go/README.md)
and [the Rust agent](../rust/README.md) are smaller ones, which leave out most of what an agent may.

The proxy depends on the rules in **bold**. The rest make an agent a good guest in its host, and
[What an Agent May Leave Out](#what-an-agent-may-leave-out) lists what's optional.

## An Agent's Life

```
for each attempt, on a new connection:
    connectAgent                      -> the agent's ID
    registerAgent                     -> how often to send keepalives
    registerPath, for each path       -> accepted, or refused with a cause
    at once, until one of them ends:
        readRequestsFromProxy         <- scrape requests
        writeResponsesToProxy         -> results
        writeChunkedResponsesToProxy  -> large results, in chunks
        readPathNoticesFromProxy      <- which paths other agents took, or left
        sendHeartBeat                 -> when nothing else has been sent
        registerPath                  -> again, for each path refused for now, or lost
    pause, then try the next endpoint, or the first
```

The agent opens the connection, never the proxy, and the proxy sends its scrape requests down it.

## Transport

- The service is `ProxyService`, in a proto with **no package**, so a call's path is `/ProxyService/<method>`.
- The agent port takes gRPC over HTTP/2: plaintext, TLS, or TLS with a client certificate. The proxy's operator chooses.
- **Send the agent's token, when it has one, as the `agent-token` request header on every call**, streams included. A
  missing or unknown token is refused with `UNAUTHENTICATED`.
- Give each unary call a deadline.
- Never log the token, a certificate, or a scrape request's `authHeader`.

### The Proxy's Limits

These are the same on every proxy, though the last two apply only with the transport filter on, where a connection is
one agent:

| Limit | Value |
|:------|:------|
| Largest message | 4 MiB |
| Open calls on a connection | 64 |
| Stream resets on a connection | 200 in 30 seconds |

And these its operator can change:

| Setting | Default | What it limits |
|:--------|:--------|:---------------|
| `proxy.internal.maxZippedContentSizeMBytes` | 5 | A result's gzipped bytes, in MiB |
| `proxy.internal.maxUnzippedContentSizeMBytes` | 10 | Its bytes once unzipped, in MiB |
| `proxy.internal.maxPathLength` | 512 | A path's characters |
| `proxy.internal.maxLabelsSizeBytes` | 8192 | The bytes of a path's labels |
| `proxy.internal.maxLabelsPerPath` | 64 | How many labels a path has |
| `proxy.internal.maxAgentInactivitySecs` | 60 | Seconds without a word from an agent before the proxy evicts it |
| `proxy.internal.scrapeRequestBacklogUnhealthySize` | 25 | Half the scrape requests the proxy queues for an agent |
| `proxy.internal.maxInFlightScrapeRequests` | 1000 | The scrapes in flight at once, all agents' together |

### The JVM Agent's Timings and Sizes

An agent can choose its own, but these work well, and the conformance suite allows for them:

| Setting | Default | What it sets |
|:--------|:--------|:-------------|
| `agent.grpc.unaryDeadlineSecs` | 30 | Seconds a unary call may take |
| `agent.internal.reconnectPauseSecs` | 3 | Seconds from one attempt to connect to the next |
| `agent.internal.heartbeatMaxInactivitySecs` | 5 | Seconds without sending before a heartbeat, and the most one may take |
| `agent.internal.rejectedPathRetrySecs` | 10 | Seconds before a refused path's retries |
| `agent.internal.rejectedPathRetryMaxSecs` | 300 | The longest wait between them |
| `agent.scrapeTimeoutSecs` | 15 | Seconds a scrape may take |
| `agent.http.maxContentLengthMBytes` | 10 | The largest body, in MiB, before gzip |
| `agent.minGzipSizeBytes` | 512 | The largest text body sent without gzip |
| `agent.chunkContentSizeKbs` | 32 | The gzipped size, in KiB, from which a body goes in chunks, and a chunk's most |

## Connecting

The proxy gives the agent an ID, which every later request carries as `agent_id`. How it arrives depends on whether the
proxy's operator turned the transport filter off, as they must with anything in between that handles HTTP/2 itself,
such as nginx, Envoy, or a service mesh:

| Transport filter | Call | Where the ID is |
|:-----------------|:-----|:----------------|
| On, the default | `connectAgent` | The `agent-id` **response header** |
| Disabled | `connectAgentWithTransportFilterDisabled` | `AgentInfo.agent_id` in the answer |

The proxy refuses the other call with `FAILED_PRECONDITION`, a status it answers neither call with for any other reason.
So an agent can be told which to make, as the JVM's is by `agent.transportFilterDisabled`, or find out, as the Go
and Rust agents do: when the first is refused so, make the other on the same connection. Remember the answer for each
proxy, since a proxy logs and counts every call it refuses.

- **Take a new ID on every connection.** With the filter on, the ID belongs to the connection, and a call that names
  another is refused. The proxy forgets it when the connection closes. Take it from the answer to every `connectAgent`,
  since a reverse proxy can keep its connection open, and the proxy then gives the next agent on it a new one.
- **With the filter on, a connection serves one agent.** The proxy refuses another at [`registerAgent`](#registeragent),
  telling it to have the filter turned off, until the first has left, which the end of its `readRequestsFromProxy`
  tells. So open that stream as soon as the paths are registered: 10 seconds after an agent's last call without it, the
  proxy gives the connection to the next that asks.
- **Make every call of an attempt on one connection.** Don't let a client library balance or pool them. A connection can
  stop taking calls while its open streams go on (HTTP/2's `GOAWAY`): nginx does this to one that is an hour old, or has
  taken 1,000 calls, and a proxy to one past its `proxy.grpc.maxConnectionAgeSecs`. With the filter off, later calls can
  go on another connection. So can a call the old one never took, which most gRPC libraries send again by themselves. An
  agent whose library doesn't has to: one that starts over instead does so for ever if it has so many paths that nginx's
  limit falls among the calls that open its streams. With the filter on, connect again.
- An agent should refuse an ID that is blank, longer than 64 characters, or has a control or invisible formatting
  character in it, and count the attempt as failed. It ends up in the agent's logs.

## Registering

### `registerAgent`

| Field | What to send |
|:------|:-------------|
| `launch_id` | A random string made once when the agent starts, and kept across reconnects. It's how the proxy knows a new connection is the same agent |
| `agent_name`, `host_name` | What the proxy's dashboard and service discovery call the agent, and the machine it's on |
| `consolidated` | Whether other agents may serve the same paths |
| `proxy_endpoints`, `current_endpoint_index` | The proxies the agent was given, in order, and the one this is |
| `stream_keepalives` | `true`, once the agent skips keepalives (see [Keepalives](#keepalives)) |
| `path_notices` | `true`, once the agent reads them and takes paths back as [Path Takeovers](#path-takeovers) says |
| `dashboard_relay` | `false`, unless the agent implements it (see [What an Agent May Leave Out](#what-an-agent-may-leave-out)) |

An answer with `valid` false fails the attempt. Log its `reason`, which can say what the proxy's operator has to change.
Keep `stream_keepalive_millis` from the answer. Register once on each connection, before opening its streams: with the
transport filter on, registering again ends the ones that are open there.

### `registerPath`

- `path` has no leading slash. The proxy refuses one with whitespace, a control or invisible formatting character, `?`,
  or `#`; one that isn't a single segment, a `\`, `%2F`, and `%5C` counting as a slash; and `.` or `..`, with either dot
  as `%2E` and whatever follows a `;`. Check each path when the agent starts, where a mistake can be fixed.
- `labels` is a JSON object of strings, in a string: `{"team":"orders"}`, or `{}`.
- `target_url` is shown on the dashboard. The JVM agent sends `in-process` for metrics its host serves directly.
- `path_source` is `STATIC` for a path the agent was configured with.
- `reclaim` is `false`, but for a path another agent took, or one the proxy refused and has since said is free (see
  [Path Takeovers](#path-takeovers)).

**Ask for several paths at once.** An agent that waits for each answer before it asks for the next path takes a round
trip for each: 1,000 paths over a link with a 40 ms round trip take 40 seconds, on every connect. The JVM, Go, and Rust
agents ask for up to 16 at once, which leaves room under the proxy's [64 open calls](#the-proxys-limits). The answers
can come in any order, so with more paths than one of the proxy's limits allows, which of them it refuses can change
from one connect to the next. Once a call fails, end the others: one the proxy never answers would hold up the next
attempt until its deadline.

The answer's `rejection_cause` says whether a refused path is worth another try on this connection:

| Cause | Retry |
|:------|:------|
| `HELD_BY_ANOTHER_IDENTITY`, `CONSOLIDATION_MISMATCH`, `HELD_BY_ANOTHER_AGENT`, `PATH_FULL`, `PATH_BUDGET_FULL` | Yes |
| Any other, and any the agent doesn't know | **No** |

- A refused path doesn't end the connection while the agent serves another, or has one to retry. An agent left with
  neither should fail the attempt, so it moves on to its next proxy.
- `INVALID_AGENT` says nothing of the path: the proxy no longer knows the agent, as a [heartbeat](#heartbeats)'s answer
  can say too. The connection is over, or the attempt has failed, so connect again, and don't count the path as refused.
- Pace the retries. At its defaults, the JVM agent waits 10 seconds twice, then 20, 40, and so on, up to 5 minutes. Make
  only a few at once, since every path can fall due together, and a connection may have only
  [so many calls open](#the-proxys-limits).
- Don't wait out the pause when the proxy says the path is free (see [Path Takeovers](#path-takeovers)).
- Register every path again after a reconnect, refused ones included.

## While Connected

**The end of any stream ends the connection, whether or not it ended with an error.** The proxy closes
`readRequestsFromProxy` when it evicts an agent, and a reverse proxy can end one stream and leave the rest open. An
agent that carried on would look connected and answer nothing. Each response stream's own reply comes only when the
stream ends, so wait for it, or its end goes unnoticed until the next result is sent.

There are two exceptions: an older proxy's `UNIMPLEMENTED` answer to `readPathNoticesFromProxy`
([Path Takeovers](#path-takeovers)), and the two dashboard streams, which an agent that has them opens again by
themselves.

### Scrape Requests

- **Skip a `ScrapeRequest` with `keepalive` set.** It names no scrape.
- Answer several at once, up to a limit, so one slow path doesn't hold up the others. The proxy queues only so many for
  an agent, and answers a scrape past them with a 503.
- Stop a scrape after the agent's own timeout, or `scrape_timeout_millis` when it's set and shorter. Count
  `scrape_timeout_millis` from when the request arrived, any wait for its turn included: past it, nobody is waiting. A
  scrape whose wait used it up gets a 408 at once, without a fetch, or a few targets that never answer hold up every
  other path's scrapes. When it isn't set, the client sent no timeout, and the agent's own is the only one.
- Go on reading the stream while scrapes wait their turn, since the wait of a request the agent hasn't read isn't
  counted. The JVM, Go, and Rust agents each have room for 1,000 waiting, the most the proxy has in flight by default.
- `encodedQueryParams` is the scrape's query string, still encoded. Pass its `name[]` parameters on.
- `accept` is the scrape's `Accept` header, Prometheus's or any other client's. **Unless the request has `protobuf` set,
  keep only its entries for `text/plain`, `application/openmetrics-text`, and `*/*`, and of those none that names
  protobuf in a parameter**. The proxy then handles the body as text, and a protobuf body wouldn't survive: a release
  before native histograms never sets `protobuf`, and no proxy does for a consolidated path, whose agents' bodies it
  joins. Do the same when the agent itself reads a path's body and can read only text. Taking out
  `application/vnd.google.protobuf` alone isn't enough: Spring Boot answers `application/*` in protobuf, and the
  Prometheus Java client looks for the type anywhere in the header.
- An embedded agent runs its host's code to collect metrics. Whatever that code does, it should fail only its scrape: a
  crash is a 503, and a call that outlasts its scrape is left behind, and not made again until it returns, or each
  scrape would add another. Give one that's told to stop at its scrape's timeout a moment to do so first, as this
  repository's agents do: a scrape waiting behind it would otherwise be refused, though the call was ending.

### Results

**Send one result for each scrape request, with its `scrape_id` and the agent's `agent_id`.** A late one is ignored.

| What happened | `status_code` | `valid_response` |
|:--------------|:--------------|:-----------------|
| The body was collected | 200 | `true` |
| The target answered with an error | The target's status | `false` |
| The agent has no such path | 404 | `false` |
| It took too long | 408 | `false` |
| The body is over the agent's limit | 413 | `false` |
| It couldn't be collected | 503 | `false` |

- `content_type` is the body's. When it's unknown, send `text/plain; version=0.0.4; charset=utf-8`. A text body is UTF-8.
- **Send a protobuf body gzipped, whatever its size**, with its `content_type` whole. `content_as_text` is a string,
  which can't hold its bytes.
- The proxy decides by `status_code`, and drops the body of a result whose status isn't a success. No proxy reads
  `valid_response` today, but set it as the table says.
- `failure_reason` goes in the proxy's logs and activity feed, so keep credentials and URLs out of it. Send `url` only
  when the request has `debug_enabled`.

A body can go in three ways. Where one gives way to the next is up to the agent, as long as every message fits the
proxy's largest:

| Body | How it goes |
|:-----|:------------|
| Small, and text | `ScrapeResponse`, in `content_as_text` |
| Larger, or protobuf | `ScrapeResponse`, gzipped, in `content_as_zipped`, with `zipped` true |
| Large even gzipped | In chunks, on `writeChunkedResponsesToProxy` |

### Chunks

A chunked result is one header, its chunks in order, and one summary, each a `ChunkedScrapeResponse`:

1. `HeaderData`: the fields a `ScrapeResponse` has, without a body. **`header_zipped` must be `true`**: the proxy reads
   the chunks as gzip.
2. `ChunkData`, for each part of the gzipped bytes:
   - `chunk_count` is the chunk's number, **from 1**.
   - `chunk_byte_count` is the length of `chunk_bytes`.
   - `chunk_checksum` is the CRC-32 of **all the gzipped bytes so far**, this chunk's included, not of the chunk alone.
3. `SummaryData`: how many chunks there were, how many gzipped bytes in all, and the final CRC-32.

The CRC-32 is the one zip and gzip use (IEEE 802.3), as an unsigned number in the `int64`. The proxy checks every
count and checksum, and answers a scrape whose transfer fails one with a 502.

Chunks of different scrapes may be mixed on the stream, since each names its scrape. Sending one transfer at a time is
simpler, and all the JVM agent does.

### Heartbeats

The proxy evicts an agent it hasn't heard from for a while, a minute unless its operator set another time.

- **Send a heartbeat after 5 seconds in which the agent sent nothing.** The operator's time may be shorter than a
  minute, so don't stretch the interval.
- **An answer with `valid` false means the proxy no longer knows the agent.** End the connection and start again.
- A heartbeat that fails may be a passing problem. Three in a row are a connection that's gone, though nothing closed
  it, so give each a short deadline.
- **Don't count one that fails while a result is going out,** and start the count again. On a slow link, a heartbeat waits
  behind a large result's chunks, longer than its deadline, though the connection works. Take a message for sent once
  the transport has room for the next, not once it's queued.

### Keepalives

Heartbeats keep the connection busy but not its streams, and a reverse proxy such as nginx closes a stream that has been
quiet for its timeout. So each side also sends keepalives: messages with only `keepalive` set.

- An agent that registered with `stream_keepalives` gets them on `readRequestsFromProxy`, and skips them there.
- **When `stream_keepalive_millis` isn't 0, send one on each of the two response streams once it has been quiet that
  long.** Count each stream's quiet by itself: results on one don't keep the other open.
- **When it's 0, send none.** The proxy may be one that would take a keepalive for a result.
- **When it isn't 0, end the connection once `readRequestsFromProxy` or `readPathNoticesFromProxy` has been quiet a
  minute longer than that,** and start again. The proxy sends its keepalives on both at that interval, so the stream's
  connection has gone, though nothing closed it. Heartbeats needn't show it: behind a reverse proxy that has retired
  the connection, they go over a newer one, while the streams stay on the old one, and no scrape reaches the agent.

### Path Takeovers

A registration takes its path over from the agent that serves it only if both have the same identity and neither is
consolidated. That agent stays connected without the path. An agent's identity comes from its token: with no tokens, or
one they all share, every agent has the same. The proxy refuses a path that an agent of another identity serves as
`HELD_BY_ANOTHER_IDENTITY`, and, when only one of the two agents is consolidated, as `CONSOLIDATION_MISMATCH`. Two
consolidated agents of one identity share the path.

The proxy tells an agent that registered with `path_notices` of a takeover on a stream of its own,
`readPathNoticesFromProxy`. Each `PathNotice` names a path and who holds it now, in `held_by_agent_id` and
`held_by_agent_name`, or nobody, once the path is free for the agent: no other serves it, or only one it can join.

- **Register a path another agent took with `reclaim` set, until the proxy accepts it, reconnects included.** The proxy
  then gives it back only if no other agent serves it, and otherwise refuses it as `HELD_BY_ANOTHER_AGENT`. Without
  `reclaim`, the two agents would take it from each other for as long as both run.
- **With several proxies, remember each one the path was lost at, and set `reclaim` at every proxy until each of those
  has accepted it.** Another proxy can give the path back while the agent that took it still serves it at the first.
  Tell the proxies apart by their entries in the agent's list. One remembered for too long does no harm, since a proxy
  where the path is free accepts a reclaim at once.
- **Count a path as lost at a proxy that refuses it as `HELD_BY_ANOTHER_AGENT`, whether or not a notice says so.** The
  connection can end before the agent reads the notice, and a gateway may not pass it on.
- **Don't forget that a path was lost when the proxy refuses it for a cause that can't clear.** The agent doesn't ask
  again on that connection, and on the next it still sets `reclaim`.
- **Reclaim it at once, and start the waits between retries over, whenever it may have come free: when a notice says
  nobody holds it, and after a reconnect.** The proxy says so only once, and only to a connection it knows is waiting,
  so if that reclaim fails, nothing brings the next one forward. The proxy keeps only the last notice of a path that the
  agent hasn't read, so the one that says it's free can come without the one that said it was taken.
- Otherwise, reclaim it at the pace of a refused path's retries, since the proxy tells only so many waiting agents.
- **Do the same for a path the proxy refused the agent, though the agent never had it.** The proxy says nobody holds it
  once the agents that did have left, if it refused the path as `HELD_BY_ANOTHER_IDENTITY`, `HELD_BY_ANOTHER_AGENT`, or
  `CONSOLIDATION_MISMATCH`. It tells several waiting agents together, so without `reclaim` one would take the path from
  another that had just got it. A consolidated agent's reclaim joins the others on the path.
- Expect that notice at once only if the agent that left had this one's identity and its `consolidated` setting. The
  proxy tells any other, though only the last agent of each other identity to ask for the path, once the path has been
  free for `proxy.internal.freedPathNoticeDelaySecs` (30 seconds by default), and not at all if an agent has registered
  it by then, so that an agent that restarts gets its path back. If that agent is consolidated, though, the proxy tells
  the waiting consolidated agents of its identity then, and their reclaims join it.
- **Take a notice that comes while a registration of its path is being answered as the later word.** They come on
  different streams, so the agent can read that it lost a path again before it reads that it got it back. A reclaim of
  a path the agent already has is accepted, so when in doubt, send one.
- Skip a notice with no path, which is a keepalive. The proxy sends them whatever the agent said at registration.
- A proxy older than the notices answers the call as `UNIMPLEMENTED`. Carry on without the stream then, or the agent
  would reconnect to that proxy without end. The answer can come once the stream has opened, as from a gateway that
  doesn't know the call.

## Reconnecting

- Pause between attempts.
- Never give up, whatever the failure. A refused token may be taken after the proxy's next restart.
- Dial again on each attempt. gRPC channels back off by themselves, for up to 2 minutes, so an agent that keeps one
  channel must reset its backoff, or make a new channel each time.
- With several proxies, **an attempt that never registered moves on to the next, and a connection that registered and
  then dropped goes back to the first**. The list is an order of preference.

## Stopping

Close the connection. The proxy then drops the agent's paths and fails its scrapes in flight. Stop promptly, connected
or not: an embedded agent's host is waiting to exit.

## What an Agent May Leave Out

| Feature | How to leave it out | What it costs |
|:--------|:--------------------|:--------------|
| Path takeover notices | `path_notices` false, and never call `readPathNoticesFromProxy` or set `reclaim` | An agent whose path another agent takes isn't told, and takes it back when it next reconnects |
| Its dashboard on the proxy | `dashboard_relay` false, and never call the two dashboard streams | The proxy's screens page has no tab for it |
| Native histograms | Keep only the text formats in every `accept`, whatever the request's `protobuf` says | Prometheus, which reads them only in protobuf, gets the classic ones alone |
| Tracing | Ignore `trace_context` | The agent's part of a scrape isn't in its trace |
| Scrape now | Ignore `dashboard_scrape` | The agent counts the dashboard's scrapes as Prometheus's |
| Removing a path | Never call `unregisterPath` | A path goes only when the agent disconnects |

Releases before the notices and the dashboard are agents like this, and the proxy still supports them.

## The Conformance Suite

`AgentConformanceTest` starts a real proxy and checks an agent the way the proxy and Prometheus see it. It runs the JVM's
agent unless it's given a program that wraps another:

```bash
./gradlew harnessTest --tests '*AgentConformanceTest'
./gradlew harnessTest --tests '*AgentConformanceTest' -PconformanceAgent=path/to/program
```

It waits long enough for an agent with the JVM agent's default timings, so the program needs no settings for them. For
an agent that leaves out native histograms, add `-PconformanceLeavesOut=protobuf`, or the suite's protobuf case fails;
for one that leaves out path takeover notices, `-PconformanceLeavesOut=notices`; and for both, `protobuf,notices`.

### The Program

The suite starts the program for each agent a case needs. The Go agent's is
[`go/internal/conformance`](../go/internal/conformance/main.go), which `make go-conformance` runs, and the Rust agent's is
[`rust/internal/conformance`](../rust/internal/conformance/src/main.rs), which `make rust-conformance` does. The suite
gives the connection in the environment:

| Variable | Value |
|:---------|:------|
| `PROMETHEUS_PROXY` | The proxies, as `host:port`, separated by commas |
| `PROMETHEUS_AGENT_TOKEN` | The agent's token, when it has one |
| `PROMETHEUS_PROXY_CERT` | The certificate to trust, as PEM. Set, the agent connects with TLS |
| `PROMETHEUS_PROXY_AUTHORITY` | The name to check the proxy's certificate for, set whenever `PROMETHEUS_PROXY_CERT` is |

And what the agent is and serves in its arguments, any of which may be missing but `--name`:

| Argument | Meaning |
|:---------|:--------|
| `--name <name>` | The agent's name |
| `--path <path>=<file>` | Serve the file's bytes at the path. Can be repeated |
| `--protobuf <path>=<file>` | Serve the file's bytes at the path, as protobuf, to a scrape that asks for it, and nothing to one that doesn't. Can be repeated |
| `--slow <path>` | Serve a path that takes two minutes to collect |
| `--failing <path>` | Serve a path that can't be collected |
| `--echo <path>` | Serve what the scrape asked for, as described below |
| `--label <name>=<value>` | Give every path the label. Can be repeated |
| `--client-cert <file>`, `--client-key <file>` | Present this certificate, PEM files both |
| `--consolidated` | Share its paths |
| `--transport-filter-disabled` | Connect to a proxy with its transport filter disabled. An agent that finds out by itself can ignore it |

The echo path serves one metric, with the `Accept` header and the `name[]` parameters its source was given, the names
sorted and separated by commas:

```
conformance_request{accept="text/plain;version=0.0.4",names="up,process_cpu_seconds_total"} 1
```

The program runs until it gets `SIGTERM`, then exits with 0 within 10 seconds. One that exits before that fails its
case. What it prints goes to `build/reports/conformance/<name>-<n>/agent.log`, which a failure names.
