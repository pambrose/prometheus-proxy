# Filtering Protobuf: Design

Date: 2026-12-24. Status: approved.

Follows [Native Histograms Through the Proxy](2026-12-23-native-histograms-design.md), which left filtered paths on
text.

## Why

A path with a metric filter gets classic histograms, because the filter reads only text. Two reasons to change that
before the release that first carries native histograms:

- Moving a path from classic to native histograms ends its `_bucket` series, unless the job keeps them. Done in the same
  release, that's one upgrade note. Done later, users with filters are caught by it a second time.
- A target that answers a filtered path in protobuf unasked is let through whole, denied families included.

## Goals

- A filtered path scraped by a job with `scrape_native_histograms: true` delivers the native histograms its filter
  keeps.
- A filter keeps and drops the same families whichever format the target answers in.
- No protobuf body gets past a filter unread, whatever `Accept` header the scrape sent.

## Not Goals

- Changing the text filter, whose Lean proof and copies of the Kotlin stay as they are.
- Changing the proxy or the protocol. This is the agent's work alone.
- Dropping single series or labels. Filters work on whole families, as now.
- Protobuf for consolidated paths, which stay on text.

## Approaches

1. **Keep or drop each family's bytes whole (chosen).** A protobuf body is a list of families, each with its length in
   front. The agent reads a family's name and type, then copies its bytes or skips them. What it keeps is byte for byte
   what the target sent, fields it doesn't know included.
2. **Decode the families and encode the kept ones again.** It needs Prometheus's message classes in the agent, loses any
   field they don't have, and builds an object for every sample.
3. **Leave filtered paths on text.** No work, but it keeps both problems above.

## Design

**Reading a body.** A new reader in `agent/filter` walks the body with protobuf-java's `CodedInputStream`, which the
agent already has. For each family it reads the name (field 1) and the type (field 3) and skips everything else by its
length, so the cost follows the number of series and not their size. A family with no type is a counter, the format's
default. The scrape's cancellation is checked at each family, as the text filter does at each line.

**The verdict** is the text filter's `keepFamily`, unchanged: the same patterns, deny over allow, a counter judged by
its name with and without `_total`, and a name over 1,024 characters dropped unmatched. The Java client gives a family
the same name in protobuf as in the Prometheus text format, an info family's `_info` included. Two differences: the text
format writes `_created` series, and a gauge histogram's `_gcount` and `_gsum`, as families of their own, which a rule
can drop alone, where in protobuf they go with their metric; and a rule that names an info metric without its `_info`,
which matches in OpenMetrics, doesn't in protobuf, as it doesn't in the text format.

**The `Accept` header.** For a filtered path, when the request's `protobuf` is set, the agent keeps the header's entries
for the text formats, `*/*`, and protobuf, and drops the rest, so a scrape still can't ask for a format the filter can't
read. When it isn't set, the header is cut to the text formats, as now.

**A body it can't read fails the scrape.** That's a protobuf body that is cut off or malformed, that has metrics with no
name, or whose content type names an encoding other than `delimited` or a message other than Prometheus's
`MetricFamily`. The scrape gets a 503 with the reason, as for a target whose body ends early. Prometheus couldn't read
such a body either, and letting it through would reopen the way past the filter: a scrape can ask some targets for
protobuf's text encoding. A family with neither a name nor metrics, which the Java client writes for a summary with
nothing in it and Prometheus skips, is dropped. Other bodies the filter can't read, such as an HTML error page, still
pass through, as the docs say.

**Counting.** `agent_filter_bytes_saved_total` counts both formats. `agent_filter_lines_dropped_total` stays for text,
as protobuf has no lines, and so does the `filter.lines_dropped` trace tag. The agent dashboard's "Dropped so far" gives
the lines only when there are some. There's no new metric: a count of dropped families would exist for protobuf alone,
and would need a dashboard row, a relay field, docs, and Grafana panels, to say what the bytes already show.

## Upgrade Effect

The upgrade note for native histograms covers filtered paths too: set `always_scrape_classic_histograms: true` to keep
the `_bucket` series. For a path that moves to protobuf, `agent_filter_lines_dropped_total` stops growing, so an alert
or panel that reads it should read `agent_filter_bytes_saved_total` instead.

## Docs

- The configuration page's Native Histograms and Metric Filtering sections, and the upgrade pages.
- The unreleased entries for #844 and #845 in the changelog and release notes, which say filtered paths stay on text.
- `docs/AGENT_PROTOCOL.md`, `docs/PRODUCT.md`, `docs/TESTING.md`, and `AGENTS.md`.

## Tests

- One registry, with every kind of metric, filtered in both formats by the same rules, keeps the same families.
- A native histogram that's kept arrives byte for byte, and one that's denied is gone.
- Nothing dropped gives the target's bytes back; everything dropped gives an empty body.
- A family's fields in any order, and one with no type.
- Each kind of body that fails the scrape, protobuf's text encoding among them.
- The headers from #845, on a filtered path with protobuf on: the answer is filtered, or the scrape fails.
- A container test with a real Prometheus: a filtered path's native histogram is stored, and a denied metric isn't.

## Left to the Builder

- The reader's names, and whether `MetricFilter` calls it or sits beside it, as long as `filterText` and what the Lean
  model copies don't change.
- The wording of the failure reasons and the warning.
