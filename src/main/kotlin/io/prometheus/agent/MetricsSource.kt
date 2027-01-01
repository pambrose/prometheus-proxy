package io.prometheus.agent

import io.prometheus.metrics.model.registry.PrometheusRegistry
import java.io.IOException
import java.io.OutputStream

/**
 * Metrics an embedded agent reads in-process, from the app it's embedded in, rather than by scraping a URL: an app
 * hands the agent its registry with [EmbeddedAgentConfig.Builder.source], and needs no metrics endpoint, port, or
 * credentials for the agent to read it.
 *
 * The agent calls [write] for each scrape Prometheus makes of the path, and for each one either dashboard's Scrape now
 * makes, on a thread it can block, and treats what it writes as it treats a target's body: up to its
 * `http.maxContentLengthMBytes`, and through the path's metric filter. Calls can overlap, as scrapes can, so [write]
 * must be safe to call from several threads at once, as a registry's scrape is.
 *
 * At the agent's scrape timeout, the agent interrupts the call, gives it 100 ms to return, and answers the scrape
 * whether or not it has. A call that hasn't by then, such as one blocked on a socket read, which ignores the interrupt,
 * holds its thread until it returns, and the agent doesn't call the source again until every such call has, failing its
 * scrapes meanwhile. Whatever [write] throws, short of a `VirtualMachineError` such as `OutOfMemoryError`, fails the
 * scrape it was called for, and nothing else.
 *
 * A Prometheus Java client's `PrometheusRegistry`, the one Micrometer's `PrometheusMeterRegistry` gives too, needs no
 * source of its own: [of] gives one, and the builder's [source][EmbeddedAgentConfig.Builder.source] takes the registry
 * itself. Implement this for metrics in some other form.
 */
fun interface MetricsSource {
  /**
   * Writes the metrics to [out], in a format [accept] allows, and returns the content type written.
   *
   * @param accept Prometheus's `Accept` header: the Prometheus text format, OpenMetrics, or both, with their weights.
   *   Protobuf comes first when Prometheus scrapes native histograms, unless the proxy can't carry it, or the path is
   *   consolidated, when it's left out. A source that doesn't write protobuf can ignore it. Empty when Prometheus named
   *   no format the agent can carry, for the text format. A source that picks its writer by this header, as with the
   *   Prometheus Java client's `ExpositionFormats.findWriter`, must use a text writer when that writer's `isAvailable`
   *   is false, as protobuf's is in an app without the client's `prometheus-metrics-exposition-formats` module, or the
   *   scrape fails. [of] gives a source that does this by itself.
   * @param names the names Prometheus asked for, with `name[]` parameters; empty for every metric. A name can be a
   *   metric's or one of its series', such as `latency_seconds_count` for the histogram `latency_seconds`, so the
   *   Prometheus Java client's own HTTP server, and a source [of] gives, take each metric whose name one of them starts
   *   with.
   * @param out where the metrics go. The agent closes nothing: it reads what was written once [write] returns.
   * @return the content type of what was written, such as `text/plain; version=0.0.4; charset=utf-8`; empty for the
   *   Prometheus text format, as is `null`, which a source in Java may return.
   * @throws IOException when the metrics can't be written, which fails the scrape, as a target that can't be reached
   *   does. Any other exception or error does too: only a `VirtualMachineError`, such as `OutOfMemoryError`, isn't
   *   kept to its scrape.
   * @throws InterruptedException when the call is interrupted, as the agent does at the scrape timeout, so a source in
   *   Java can let one through from a call it makes.
   */
  @Throws(IOException::class, InterruptedException::class)
  fun write(
    accept: String,
    names: Set<String>,
    out: OutputStream,
  ): String

  /** Where a [MetricsSource] of a registry comes from. */
  companion object {
    /**
     * A source of [registry]'s metrics, such as Micrometer's `PrometheusMeterRegistry.prometheusRegistry` or the
     * Prometheus Java client's `PrometheusRegistry.defaultRegistry`, read for each scrape: written in the format the
     * scrape accepts, the Prometheus text format, OpenMetrics, or, for native histograms, protobuf, with its names
     * escaped as the scrape asks, as the client's own scrape handler writes them, and only the families it names, when
     * it names any. As that handler does, it leaves out the metrics the client's `io.prometheus.exporter.filter`
     * settings exclude.
     *
     * It leaves out the agent's own metrics, which an agent with its metrics on puts in the default registry: they're
     * served at the path [agentMetricsAt][EmbeddedAgentConfig.Builder.agentMetricsAt] gives them, or on the agent's
     * metrics port, so a source of the default registry doesn't repeat them.
     */
    @JvmStatic
    fun of(registry: PrometheusRegistry): MetricsSource = RegistryMetricsSource(registry)
  }
}

/**
 * What a path served by a [MetricsSource] shows for its target, where a scraped path shows its URL: in the agent's
 * logs and dashboard, the proxy's dashboard, and a debug scrape's results.
 */
internal const val IN_PROCESS_TARGET = "in-process"

/** What a scrape of a path reads: its [url], or its [source] when the path is served in-process. */
internal data class ScrapeTarget(
  val url: String,
  val source: MetricsSource? = null,
)
