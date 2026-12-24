# Agent Protocol

What an agent must do to work with the proxy, for anyone writing one in another language. The messages are in
[`proxy_service.proto`](../src/main/proto/proxy_service.proto), whose comments describe each field. This document covers
what the proto leaves out: the order of the calls, the headers, the rules for a result's bytes, and what to do when
something fails.

[The conformance suite](#the-conformance-suite) runs these rules against a real proxy. The JVM agent is the reference
implementation, and its settings are in [`config/config.conf`](../config/config.conf).

An agent **must** follow a rule in bold for the proxy to work with it. It **should** follow one to behave well for its
host, and **may** leave out whatever the last section lists.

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
        sendHeartBeat                 -> when nothing else has been sent
        registerPath                  -> again, for each path refused for now
    pause, then try the next endpoint, or the first
```

The agent opens the connection, never the proxy, and the proxy sends its scrape requests down it.

## Transport

- The service is `ProxyService`, in a proto with **no package**, so a call's path is `/ProxyService/<method>`.
- The agent port takes gRPC over HTTP/2: plaintext, TLS, or TLS with a client certificate. The proxy's operator chooses.
- **Send the agent's token, when it has one, as the `agent-token` request header on every call**, streams included. A
  missing or unknown token is refused with `UNAUTHENTICATED`.
- Give each unary call a deadline. The JVM agent uses 30 seconds.
- Never log the token, a certificate, or a scrape request's `authHeader`.

### The Proxy's Limits

| Limit | Value |
|:------|:------|
| Largest message | 4 MiB |
| Open calls on a connection | 64 |
| Stream resets on a connection | 200 in 30 seconds |
| Zipped result | `proxy.internal.maxZippedContentSizeMBytes`, 5 MiB |
| Unzipped result | `proxy.internal.maxUnzippedContentSizeMBytes`, 10 MiB |
| Path, and its labels | `maxPathLength`, 512 characters, and `maxLabelsSizeBytes`, 8 KiB |

The limits on calls and resets apply with the transport filter on, where a connection is one agent.

## Connecting

The proxy gives the agent an ID, which every later request carries as `agent_id`. How it arrives depends on whether the
proxy's operator turned the transport filter off, as they must with nginx in between. The agent has to be told, since
each side refuses the other's call with `FAILED_PRECONDITION`.

| Transport filter | Call | Where the ID is |
|:-----------------|:-----|:----------------|
| On, the default | `connectAgent` | The `agent-id` **response header** |
| Disabled | `connectAgentWithTransportFilterDisabled` | `AgentInfo.agent_id` in the answer |

- **Take a new ID on every connection.** With the filter on, the ID belongs to the connection, and a call that names
  another is refused. The proxy forgets it when the connection closes.
- **Make every call of an attempt on one connection.** Don't let a client library balance or pool them.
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
| `path_notices`, `dashboard_relay` | `false`, unless the agent implements them (see [What an Agent May Leave Out](#what-an-agent-may-leave-out)) |

An answer with `valid` false fails the attempt. Keep `stream_keepalive_millis` from the answer.

### `registerPath`

- `path` has no leading slash. It's one segment, with no whitespace, control or invisible formatting character, `?`,
  or `#`. Check each path when the agent starts, where a mistake can be fixed.
- `labels` is a JSON object of strings, in a string: `{"team":"orders"}`, or `{}`.
- `target_url` is shown on the dashboard. The JVM agent sends `in-process` for metrics its host serves directly.
- `path_source` is `STATIC` for a path the agent was configured with.

The answer's `rejection_cause` says whether a refused path is worth another try on this connection:

| Cause | Retry |
|:------|:------|
| `HELD_BY_ANOTHER_IDENTITY`, `CONSOLIDATION_MISMATCH`, `HELD_BY_ANOTHER_AGENT`, `PATH_FULL`, `PATH_BUDGET_FULL` | Yes |
| Any other, and any the agent doesn't know | **No** |

- A refused path doesn't end the connection while the agent serves another, or has one to retry. An agent left with
  neither should fail the attempt, so it moves on to its next proxy.
- Pace the retries. The JVM agent tries again after 10 seconds, then doubles the wait for that path, up to 5 minutes.
- Register every path again after a reconnect, refused ones included.

## While Connected

**The end of any stream ends the connection, whether or not it ended with an error.** The proxy closes
`readRequestsFromProxy` when it evicts an agent, and a reverse proxy can end one stream and leave the rest open. An
agent that carried on would look connected and answer nothing. Each response stream's own reply comes only when the
stream ends, so wait for it, or its end goes unnoticed until the next result is sent.

### Scrape Requests

- **Skip a `ScrapeRequest` with `keepalive` set.** It names no scrape.
- Answer several at once, up to a limit, so one slow path doesn't hold up the others. The proxy queues at most 50 for
  an agent, and answers a scrape past them with a 503.
- Stop a scrape after the agent's own timeout, 15 seconds in the JVM agent, or `scrape_timeout_millis` when it's set
  and shorter. Past that, nobody is waiting.
- `encodedQueryParams` is the scrape's query string, still encoded. Pass its `name[]` parameters on.
- `accept` is Prometheus's `Accept` header. **Remove `application/vnd.google.protobuf` from it**, since the proxy
  handles a body as text, and a protobuf body wouldn't survive.
- An embedded agent runs its host's code to collect metrics. Whatever that code does, it should fail only its scrape: a
  crash is a 503, and a call that outlasts its scrape is left behind, and not made again until it returns, or each
  scrape would add another.

### Results

**Send one result for each scrape request, with its `scrape_id` and the agent's `agent_id`.** A late one is ignored.

| What happened | `status_code` | `valid_response` |
|:--------------|:--------------|:-----------------|
| The body was collected | 200 | `true` |
| The target answered with an error | The target's status | `false` |
| The agent has no such path | 404 | `false` |
| It took too long | 408 | `false` |
| The body is over the agent's limit, 10 MB in the JVM agent | 413 | `false` |
| It couldn't be collected | 503 | `false` |

- `content_type` is the body's. When it's unknown, send `text/plain; version=0.0.4; charset=utf-8`. The body is UTF-8.
- The proxy decides by `status_code`, and drops the body of a result whose status isn't a success. No proxy reads
  `valid_response` today, but set it as the table says.
- `failure_reason` goes in the proxy's logs and activity feed, so keep credentials and URLs out of it. Send `url` only
  when the request has `debug_enabled`.

How the body goes depends on its size, before and after gzip. The sizes are the JVM agent's defaults:

| Body | How it goes |
|:-----|:------------|
| Up to 512 bytes | `ScrapeResponse`, in `content_as_text` |
| Larger | `ScrapeResponse`, gzipped, in `content_as_zipped`, with `zipped` true |
| 32 KB or more once gzipped | In chunks, on `writeChunkedResponsesToProxy` |

### Chunks

A chunked result is one header, its chunks in order, and one summary, each a `ChunkedScrapeResponse`:

1. `HeaderData`: the fields a `ScrapeResponse` has, without a body. **`header_zipped` must be `true`**: the proxy reads
   the chunks as gzip.
2. `ChunkData`, for each part of the gzipped bytes, 32 KB at most in the JVM agent:
   - `chunk_count` is the chunk's number, **from 1**.
   - `chunk_byte_count` is the length of `chunk_bytes`.
   - `chunk_checksum` is the CRC-32 of **all the gzipped bytes so far**, this chunk's included, not of the chunk alone.
3. `SummaryData`: how many chunks there were, how many gzipped bytes in all, and the final CRC-32.

The CRC-32 is the one zip and gzip use (IEEE 802.3), as an unsigned number in the `int64`. The proxy checks every
count and checksum, and answers a scrape whose transfer fails one with a 502.

Chunks of different scrapes may be mixed on the stream, since each names its scrape. Sending one transfer at a time is
simpler, and all the JVM agent does.

### Heartbeats

The proxy evicts an agent it hasn't heard from for `proxy.internal.maxAgentInactivitySecs`, 60 seconds by default.

- **Send a heartbeat after 5 seconds in which the agent sent nothing.** The proxy's operator may have set a shorter
  limit than 60 seconds, so don't stretch the interval.
- **An answer with `valid` false means the proxy no longer knows the agent.** End the connection and start again.
- A heartbeat that fails may be a passing problem. Three in a row are a connection that's gone, though nothing closed
  it, so give each a short deadline. The JVM agent's is 5 seconds.

### Keepalives

Heartbeats keep the connection busy but not its streams, and a reverse proxy such as nginx closes a stream that has been
quiet for its timeout. So each side also sends keepalives: messages with only `keepalive` set.

- An agent that registered with `stream_keepalives` gets them on `readRequestsFromProxy`, and **must skip them**.
- **When `stream_keepalive_millis` isn't 0, send one on each of the two response streams once it has been quiet that
  long.** Count each stream's quiet by itself: results on one don't keep the other open.
- **When it's 0, send none.** The proxy may be one that would take a keepalive for a result.

## Reconnecting

- Pause between attempts. The JVM agent starts one every 3 seconds at most.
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

It waits long enough for an agent with the JVM agent's default timings, so the program needs no settings for them.

### The Program

The suite starts the program for each agent a case needs. It gives the connection in the environment:

| Variable | Value |
|:---------|:------|
| `PROMETHEUS_PROXY` | The proxies, as `host:port`, separated by commas |
| `PROMETHEUS_AGENT_TOKEN` | The agent's token, when it has one |
| `PROMETHEUS_PROXY_CERT` | The certificate to trust, as PEM. Set, the agent connects with TLS |
| `PROMETHEUS_PROXY_AUTHORITY` | The name to check the proxy's certificate for, when it isn't the endpoint's host |

And what the agent is and serves in its arguments, any of which may be missing but `--name`:

| Argument | Meaning |
|:---------|:--------|
| `--name <name>` | The agent's name |
| `--path <path>=<file>` | Serve the file's bytes at the path. Can be repeated |
| `--slow <path>` | Serve a path that takes two minutes to collect |
| `--failing <path>` | Serve a path that can't be collected |
| `--echo <path>` | Serve what the scrape asked for, as described below |
| `--label <name>=<value>` | Give every path the label. Can be repeated |
| `--client-cert <file>`, `--client-key <file>` | Present this certificate, PEM files both |
| `--consolidated` | Share its paths |
| `--transport-filter-disabled` | Connect to a proxy with its transport filter disabled |

The echo path serves one metric, with the `Accept` header and the `name[]` parameters its source was given, the names
sorted and separated by commas:

```
conformance_request{accept="text/plain;version=0.0.4",names="up,process_cpu_seconds_total"} 1
```

The program runs until it gets `SIGTERM`, then exits with 0 within 10 seconds. One that exits before that fails its
case. What it prints goes to `build/reports/conformance/<name>-<n>/agent.log`, which a failure names.
