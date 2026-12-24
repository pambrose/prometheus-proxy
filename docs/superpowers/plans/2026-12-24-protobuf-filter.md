# Filtering Protobuf Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A path with a metric filter delivers the native histograms its filter keeps, and no protobuf body gets past a
filter unread.

**Architecture:** A new reader walks a delimited protobuf body, giving each family's name, whether it's a counter, and
its byte range. `MetricFilter` judges each with its existing `keepFamily` and copies the kept ranges. `AgentHttpService`
then lets a filtered path's target be asked for protobuf. Only the agent changes.

**Tech Stack:** Kotlin, protobuf-java's `CodedInputStream`, Prometheus Java client 1.10, Kotest `StringSpec`,
Testcontainers.

**Spec:** `docs/superpowers/specs/2026-12-24-protobuf-filter-design.md`

## Global Constraints

- The proxy, `proxy_service.proto`, and the config don't change. No new metric, setting, flag, or variable.
- `filterText`, `FilterPass`, `keepFamily`, `otherNameOf`, `suffixOf`, `COUNTER_TYPE`, and the rest that
  `specs/lean/MetricFilter/Model.lean` copies stay as they are, visibility included (`LeanModelTest`).
- Kept families are byte for byte the target's.
- A protobuf body the filter can't read fails the scrape with a 503. Any other body it can't read passes through, as
  now.
- Consolidated paths, and any request that doesn't set `protobuf`, still ask for text.
- Work on a branch from `develop` in the main checkout. No commits, pushes, or PRs until the user asks.

## Review Focus

1. A family with no type field, as a proto3 writer sends a counter: a rule written with either of its names must match
   (Task 1).
2. A target that answers in protobuf unasked, through a proxy that never sets `protobuf`: must be filtered too (Task 2).
3. A filter that drops every family: a 200 with an empty body, not an error (Task 1).
4. Protobuf's text encoding, which a scrape can ask a Go target for: must fail, not pass through (Tasks 1 and 2).
5. A dashboard's Scrape now of a target that answers in protobuf unasked: filtered, and nothing counted (Task 1).

---

### Task 1: The Filter Reads Protobuf

**Files:**
- Create: `src/main/kotlin/io/prometheus/agent/filter/ProtobufFamilies.kt`
- Modify: `src/main/kotlin/io/prometheus/agent/filter/MetricFilter.kt` (`FilterOutcome`, `filterBytes`, `outcome`, KDoc)
- Test: create `src/test/kotlin/io/prometheus/agent/filter/ProtobufFilterTest.kt`; modify `MetricFilterTest.kt`

**Interfaces:**
- Produces: `internal object ProtobufFamilies` with
  - `fun requireDelimited(contentType: String)`: throws `IOException` when `encoding` is given and isn't `delimited`, or
    `proto` is given and isn't `io.prometheus.client.MetricFamily`, whatever their case.
  - `fun filter(bytes: ByteArray, ensureActive: () -> Unit, keep: (name: String, isCounter: Boolean) -> Boolean):
    ByteArray`: the kept families, or `bytes` itself when all are. Throws `IOException` for a body cut off or malformed,
    or metrics with no name.
- Changes: `FilterOutcome.linesDropped` becomes `Int?`, null for protobuf; its `text` is empty for protobuf.

- [x] **Step 1: Write the failing tests**

`ProtobufFilterTest` builds bodies with the client's `PrometheusProtobufWriter`, and by hand with `CodedOutputStream`
where the client can't write one:

- "a filter should keep and drop the same families in protobuf as in the Prometheus text format": one registry with a
  counter, gauge, classic histogram, native histogram, summary, info, and state set. For each of the rules
  `deny = ["http_requests"]`, `deny = ["http_requests_total"]`, `allow = [".*_seconds"]`, `deny = ["build_info"]`, and
  `allow = ["nothing"]`, the family names left in both formats are equal.
- "a kept family should be the target's bytes": with one family of three denied, the output equals the other two's bytes
  joined.
- "a filter that drops nothing should give back the same bytes, and one that drops everything none": `bytesSaved` is 0,
  then the body's size.
- "a family with no type should be judged as a counter": a hand-written family named `jobs_total` is dropped by
  `deny = ["jobs"]`; the same family typed as a gauge (1) is kept.
- "a family's fields should be read in any order": the name after the metrics, and the type before the name.
- "a name past the length limit should be dropped": 1,025 characters, with `deny = ["other"]`.
- "a body the filter can't read should fail": each throws `IOException`: a length past the body's end, a body cut inside
  a family, metrics with no name, a name that isn't UTF-8, and the content types `…;encoding=text` and
  `…;proto=other.Message`. A bare `application/vnd.google.protobuf` is read as delimited.
- "the filter should stop when its scrape is cancelled": `ensureActive` that throws at the second family ends it there.
- "a dashboard's preview should filter protobuf and count nothing": `previewBytes` drops the family, and `bytesSaved`
  stays 0.

In `MetricFilterTest`, the cases that use protobuf as the type that isn't text use `text/html` instead, and
`linesDropped` doesn't change for a protobuf body while `bytesSaved` does.

- [x] **Step 2: Run them and see them fail**

Run: `./gradlew unitTest --tests '*ProtobufFilterTest' --tests '*MetricFilterTest'`
Expected: FAIL; `ProtobufFamilies` doesn't exist.

- [x] **Step 3: Implement `ProtobufFamilies`**

For each family: `ensureActive()`, read its length with `readRawVarint32`, `pushLimit`, then `readTag` until 0: field 1
is the name (`readStringRequireUtf8`), field 3 the type (0, a counter, when missing), and `skipField` for the rest. The
last of a repeated field wins, as protobuf says. `getTotalBytesRead` gives the range, from the length prefix to the
family's end. Neighbouring kept ranges are copied as one.

- [x] **Step 4: Use it in `MetricFilter.outcome`**

Before the text check: when `Exposition.isProtobufContentType(contentType)`, call `requireDelimited`, then `filter` with
`keepFamily(name, if (isCounter) COUNTER_TYPE else null)`. The class KDoc says it filters both formats, and
`filterBytes`' that a protobuf body it can't read throws.

- [x] **Step 5: Run the tests, and `*LeanModelTest`, and see them pass**

### Task 2: A Filtered Path Asks for Protobuf

**Files:**
- Modify: `src/main/kotlin/io/prometheus/agent/AgentHttpService.kt` (`targetAccept`, `textOnlyAccept`, `filtered`,
  `scrapedResults`), `src/main/kotlin/io/prometheus/agent/dashboard/AgentDashboardHtml.kt` (`filterSection`)
- Test: `AgentHttpServiceTest.kt`, `MetricsSourceTest.kt`, `AgentDashboardHtmlTest.kt`

**Interfaces:**
- Consumes: `FilterOutcome` from Task 1.
- Produces: `internal fun filterableAccept(accept: String): String`, beside `textOnlyAccept`: the entries for the text
  formats, `*/*`, and `application/vnd.google.protobuf`, whatever their parameters.

- [x] **Step 1: Write the failing tests**

- "filterableAccept should keep the formats a filter reads": Prometheus's native histogram header comes back unchanged;
  `application/*`, `application/json`, and `text/html` go.
- "fetchScrapeUrl should ask a filtered path's target for text, whatever the proxy can carry" becomes two: with
  `protobufCarried = true` the target sees Prometheus's header, and with `false` it sees no `protobuf`.
- "a filtered path's protobuf answer should be filtered, asked for or not": with `protobufCarried` both true and false,
  a protobuf body of `kept_metric` and `text_metric`, denying `text_metric`, arrives gzipped with `kept_metric` alone;
  `filterLinesDropped` is null.
- "a filtered path's protobuf answer that can't be read should fail the scrape": `encoding=text` gives a 503,
  `srValidResponse` false, no body, and `scrapeCounterMsg` `failure`.
- `MetricsSourceTest`: a registry source with a filter, for `protobuf = true` and the `Accept`
  `text/plain;a=${PrometheusProtobufWriter.CONTENT_TYPE}`, answers in protobuf without `denied_metric`.
- `AgentDashboardHtmlTest`: "Dropped so far" reads `4 lines, 120 B` with lines dropped, and `120 B` with none.

- [x] **Step 2: Run them and see them fail**

Run: `./gradlew unitTest --tests '*AgentHttpServiceTest' --tests '*MetricsSourceTest' --tests '*AgentDashboardHtmlTest'`

- [x] **Step 3: Implement**

`targetAccept` gives the header whole for a request with `protobuf` and no filter, `filterableAccept` with a filter, and
`textOnlyAccept` without `protobuf`. `filtered` adds to `agent_filter_lines_dropped_total` only when `linesDropped`
isn't null, and to `agent_filter_bytes_saved_total` always. Update the comments that say a filter reads only text.

- [x] **Step 4: Run the tests and see them pass**

### Task 3: A Real Prometheus, and the Docs

**Files:**
- Modify: `src/test/kotlin/io/prometheus/containers/ContainersNativeHistogramTest.kt`
- Modify: `website/prometheus-proxy/docs/configuration/agent.md` (Native Histograms, Metric Filtering), `advanced.md`
  (the trace tag), `monitoring.md` (the two counters), `upgrading.md`, `embedded-upgrading.md`
- Modify: `CHANGELOG.md`, `RELEASE_NOTES.md`, `AGENTS.md`, `docs/AGENT_PROTOCOL.md`, `docs/PRODUCT.md`,
  `docs/metrics-and-grafana.md`, `docs/TESTING.md`

- [x] **Step 1: Change the container test's filtered case**

"a filtered path gives the native histogram, and none of the families its filter drops": the `filtered` job keeps
`Forms(native = true)`, and `prometheus_build_info{job="filtered"}` still has no series. Update the class KDoc.

Run: `RUN_CONTAINER_TESTS=true ./gradlew test --tests '*ContainersNativeHistogramTest'`
Expected: 4 of 4 pass.

- [x] **Step 2: Update the docs**

- A filtered path is no longer in the list of paths that stay on text. The fail-open note says a protobuf body the
  filter can't read fails the scrape, and why.
- `agent_filter_lines_dropped_total` counts text only: read `agent_filter_bytes_saved_total` for a path that moves to
  protobuf. In the release notes, under Before you upgrade.
- The unreleased entries for #844 and #845 say what's true with this in: filtered paths carry native histograms, and a
  filtered path's target is asked only for formats the filter reads.
- `docs/TESTING.md` names `ProtobufFilterTest` in its package's section (`TestingGuideTest`).
- `docs/AGENT_PROTOCOL.md`: an agent keeps to text when it reads bodies only as text; the JVM agent isn't the example.

- [x] **Step 3: Run every check**

`./gradlew detekt lintKotlinMain lintKotlinTest build koverVerify koverVerifyPerClass`, with `make codescene` and `make
build-site` alongside, then `make consumer-check`, which embeds the agent under Maven's protobuf-java.
