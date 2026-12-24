# Native Histograms Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A Prometheus job with `scrape_native_histograms: true` gets its targets' native histograms through the proxy.

**Architecture:** The proxy tells the agent, in each scrape request, that it can carry a protobuf answer. The agent then
forwards Prometheus's `Accept` header whole and sends a protobuf body gzipped. The proxy holds that body as bytes from
gunzip to the response, beside the text path, which is unchanged.

**Tech Stack:** Kotlin, protobuf 3 and gRPC, Ktor server and client (CIO), Prometheus Java client 1.10, Kotest
`StringSpec`, MockK, Testcontainers.

**Spec:** `docs/superpowers/specs/2026-12-23-native-histograms-design.md`

## Global Constraints

- `ScrapeRequest.protobuf` is field 12. No other message changes.
- Text only, as now, for: a path with a metric filter, a consolidated path, and any scrape whose request doesn't set
  the field.
- No new setting, CLI flag, or environment variable.
- `mergeContentTexts`, `Exposition.endsWithEofLine`, `String.withoutEofLine`, and `MetricFilter` stay as they are: the
  Lean models hold copies of them.
- No commits, pushes, or PRs until the user asks. Work in the `native-histograms` worktree.
- Harness ports are fixed and shared with the main checkout: check that no other test run is going before a harness run.

## Review Focus

1. A small protobuf body, under `minGzipSizeBytes`: must be gzipped all the same, not decoded as text (Task 1).
2. An older proxy, which never sets the field: the target must be asked for text alone (Task 1).
3. A target with no protobuf writer that answers OpenMetrics to an `Accept` offering both: served as text (Task 2).
4. A protobuf body past `maxUnzippedContentSizeMBytes`, or the result budgets: 413 or 503, and its charge given back
   (Task 2).
5. A target that answers protobuf unasked on a consolidated path: both agents' families reach Prometheus (Task 2).

---

### Task 1: The Agent Asks For and Sends Protobuf

**Files:**
- Modify: `src/main/proto/proxy_service.proto` (`ScrapeRequest`), `src/main/kotlin/io/prometheus/common/Exposition.kt`,
  `src/main/kotlin/io/prometheus/agent/AgentHttpService.kt`, `src/main/kotlin/io/prometheus/agent/MetricsSource.kt`
  (KDoc), `src/main/kotlin/io/prometheus/agent/RegistryMetricsSource.kt` (comments)
- Test: `AgentHttpServiceTest.kt`, `MetricsSourceTest.kt`, `ExpositionTest.kt`

**Interfaces:**
- Produces: `ScrapeRequest.protobuf: Boolean`; `Exposition.PROTOBUF_MEDIA_TYPE: String`;
  `Exposition.isProtobufContentType(contentType: String): Boolean`, by media type, whatever its case and parameters.

- [x] **Step 1: Add the proto field and `Exposition.isProtobufContentType`, with its test**

`isProtobufContentType` is true for `application/vnd.google.protobuf`, for
` Application/Vnd.Google.Protobuf ; encoding=delimited`, and false for `""`, `text/plain`, and `application/protobuf`.

- [x] **Step 2: Write the failing agent tests**

- "fetchScrapeUrl should ask the target for protobuf when the proxy can carry it": `protobuf = true`, no filter; the
  `Accept` the target sees equals `prometheusNativeHistogramAccept`.
- The existing "should not ask the target for protobuf" test stays: its request leaves the field unset.
- "a filtered path should ask for text, whatever the proxy can carry": `protobuf = true` with a filter; the `Accept` has
  no `protobuf`.
- "a protobuf body should be sent gzipped, byte for byte, however small": the target answers 0x00..0xFF; `srZipped` is
  true, `srContentAsText` is empty, and gunzipping `srContentAsZipped` gives the same 256 bytes.
- `MetricsSourceTest`: an unfiltered path served by `MetricsSource.of(registry)`, with a client `Histogram`, a request
  with `protobuf = true` and Prometheus's `Accept`, answers in `application/vnd.google.protobuf`; without the field, in
  text.

- [x] **Step 3: Run them and see them fail**

Run: `./gradlew unitTest --tests '*AgentHttpServiceTest' --tests '*MetricsSourceTest' --tests '*ExpositionTest'`

- [x] **Step 4: Implement**

A private `targetAccept(request: ScrapeRequest, filter: MetricFilter?): String` gives `request.accept` when
`request.protobuf && filter == null`, else `textOnlyAccept(request.accept)`. `prepareRequestHeaders` and `callSource`
take the result. `scrapedResults` gzips when the body is over `minGzipSizeBytes` or is protobuf.

- [x] **Step 5: Run them and see them pass**

### Task 2: The Proxy Carries Bytes

**Files:**
- Modify: `src/main/kotlin/io/prometheus/proxy/ProxyUtils.kt`, `ScrapeBodies.kt`, `ScrapeDispatch.kt`,
  `ScrapeRequestWrapper.kt`, `ProxyHttpRoutes.kt`
- Test: `ProxyUtilsTest.kt`, `ScrapeBodiesTest.kt`, `ScrapeDispatchTest.kt`

**Interfaces:**
- Consumes: Task 1's field and `Exposition.PROTOBUF_MEDIA_TYPE`.
- Produces: `class BinaryBody(val bytes: ByteArray)` in `ProxyUtils.kt`; `binary: BinaryBody? = null` on
  `DecodedContent`, `ScrapeRequestResponse`, and `ResponseResults`, whose text is then empty;
  `ByteArray.unzip(maxSize: Long, binary: Boolean = false, take: (Long) -> Unit = {}): DecodedContent`;
  `ScrapeBodies.decode(scrapeRequest, results, binary: Boolean)`; `ScrapeRequestWrapper(protobufVal: Boolean = false)`,
  set in `ScrapeDispatch.createScrapeRequest` from the path's `AgentContextInfo.isConsolidated`.

- [x] **Step 1: Write the failing tests**

- `ScrapeBodiesTest`: a binary body of bytes 0x00..0xFF, gzipped, decodes to the same bytes with empty text and a
  `byteCount` of 256; the budget holds 256 for it, and 0 after `close()`; one past `maxBytes` throws
  `ContentTooLargeException` and leaves the budget at 0.
- `ScrapeDispatchTest`: a gzipped protobuf result comes back in `binary`, with its content type's `proto` and `encoding`
  parameters kept; a request to an exclusive path sets `protobuf`, and one to a consolidated path, of one agent or two,
  doesn't; two protobuf responses merge into both bodies end to end; `holdsAnything` is true for a protobuf body and
  false for an empty one; an OpenMetrics answer on a path that offered protobuf is served as text.
- `ProxyUtilsTest`: `respondWith` answers a `BinaryBody` with the same bytes, `Cache-Control`, `nosniff`, and `sandbox`.

- [x] **Step 2: Run them and see them fail**

Run: `./gradlew unitTest --tests '*ProxyUtilsTest' --tests '*ScrapeBodiesTest' --tests '*ScrapeDispatchTest'`

- [x] **Step 3: Implement**

`buildSuccessResponse` decides `binary` once, from the parsed content type it serves, so the body and its type agree.
`mergeResponseResults` joins the served format's `binary` bodies end to end, and passes a single one on uncopied.
`recordScrapeOutcome`'s `contentLength` is the bytes' size for a binary body.

- [x] **Step 4: Run them, and `LeanModelTest`, and see them pass**

### Task 3: End to End

**Files:**
- Modify: `src/test/kotlin/io/prometheus/harness/EmbeddedAgentApiTest.kt` (its ports, so none is added)
- Create: `src/test/kotlin/io/prometheus/containers/ContainersNativeHistogramTest.kt` and its config resources
- Modify: `docs/TESTING.md`

- [x] **Step 1: Harness case.** "a source's native histogram should reach the scrape in protobuf": an embedded agent with
  `source(path, registry)` of a client `Histogram`; a GET through the proxy with Prometheus's native-histogram `Accept`
  answers in protobuf, and its bytes equal what `ExpositionFormats`' protobuf writer writes for the registry.

- [x] **Step 2: Container case.** A Prometheus with `scrape_native_histograms: true` scrapes, through the proxy and the
  agent images, its own `/metrics`; `histogram_count(prometheus_http_request_duration_seconds)` comes to at least one
  series for the job.

- [x] **Step 3: Run both**

Run: `./gradlew harnessTest --tests '*EmbeddedAgentApiTest'`, then
`RUN_CONTAINER_TESTS=true ./gradlew test --tests '*ContainersNativeHistogramTest'`

### Task 4: Docs

**Files:**
- Modify: `website/prometheus-proxy/docs/`: `configuration/agent.md` (the "Text exposition formats only" note becomes a
  Native Histograms section, and the filter's fail-open note), `embedded-agent.md`, `web-dashboard.md`, `upgrading.md`,
  `embedded-upgrading.md`, `alternatives.md` if it compares histograms; `CHANGELOG.md`; `RELEASE_NOTES.md` (Unreleased);
  `docs/DESIGN.md` and `AGENTS.md` where they say a scrape is text

- [x] **Step 1: Write them.** The upgrade notes give the effect in the spec's Upgrade Effect section, and
  `always_scrape_classic_histograms: true` as what keeps the `_bucket` series.
- [x] **Step 2: Full check.** `./gradlew detekt lintKotlinMain lintKotlinTest build -x test`, the unit and harness
  suites, `koverVerify koverVerifyPerClass`, `make build-site`, and `make codescene`.
