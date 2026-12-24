# Native Histograms Through the Proxy: Design

Date: 2026-12-23. Status: approved.

## Why

Prometheus scrapes native histograms only in its protobuf format. The agent and proxy carry a scrape as text, so the
agent drops protobuf from the `Accept` header it forwards, and Prometheus gets classic histograms alone. In the
December competitive analysis one target was scraped four ways: a direct scrape and PushProx kept its native histograms,
and release 4.11.0 lost them. Native histograms have been stable since Prometheus 3.8.

## Goals

- A path scraped by a Prometheus job with `scrape_native_histograms: true` delivers its target's native histograms.
- Any mix of agent and proxy versions keeps working, on text as today.
- The size limits and the in-flight result budgets hold for a protobuf body as they do for a text one.

## Not Goals

- Filtering protobuf. A path with a metric filter stays on text; a protobuf filter can follow on its own.
- Merging agents' protobuf bodies by choice. A consolidated path stays on text.
- Native histograms among the agent's and the proxy's own metrics, which stay classic-only (`MetricBuilders`).
- A setting. Prometheus's `scrape_native_histograms`, per job and off by default, is the switch.

## Approaches

1. **Carry protobuf as bytes (chosen).** The proxy keeps a protobuf body as bytes from gunzip to the response.
2. **Carry the bytes in a Latin-1 string,** as the prototype did. Less code, but every reader of the body would have to
   know the string isn't text.
3. **Wait for OpenMetrics 2.0,** which writes native histograms as text. Prometheus has it only behind a feature flag.

## Design

**Protocol.** `ScrapeRequest` gains `bool protobuf = 12`: the proxy can carry the target's answer in protobuf. The proxy
sets it for a path that isn't consolidated. An older proxy leaves it false, and an older agent ignores it and asks for
text. No response message changes: a protobuf body is always sent gzipped, whatever its size, since the plain form is a
`string` field, which can hold only UTF-8.

**Agent.** It forwards Prometheus's `Accept` header whole to the target, or to an in-process source, when the request's
`protobuf` is set and the path has no filter. Otherwise it drops protobuf from the header, as now.

**Proxy.** A gzipped result whose content type is protobuf is decoded into bytes, charged and limited as it's unzipped,
and served as those bytes. Its text is empty, so nothing reads it as text.

**Consolidated paths.** Their agents can answer in different formats, one target having no protobuf or one agent being
older, and the proxy serves only one format, leaving out the others' series. Asking for text avoids that. A target that
answers in protobuf unasked is still served; two such bodies are joined end to end, which the delimited format allows.

**Scrape now,** on either dashboard, asks for `text/plain`, so it shows a text body as before.

## Upgrade Effect

A job that already sets `scrape_native_histograms: true` gets classic histograms through the proxy today. Once the proxy
and the agent are both upgraded, Prometheus keeps only the native form of a histogram that has both, so queries of its
`_bucket` series find nothing new unless the job also sets `always_scrape_classic_histograms: true`. The changelog,
release notes, and upgrade pages say so.
