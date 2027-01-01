package io.prometheus.agent

import io.prometheus.agent.AgentMetrics.Companion.LAUNCH_ID
import io.prometheus.metrics.config.EscapingScheme
import io.prometheus.metrics.config.ExporterFilterProperties
import io.prometheus.metrics.config.PrometheusProperties
import io.prometheus.metrics.expositionformats.ExpositionFormats
import io.prometheus.metrics.model.registry.MetricNameFilter
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.metrics.model.snapshots.CounterSnapshot
import io.prometheus.metrics.model.snapshots.DataPointSnapshot
import io.prometheus.metrics.model.snapshots.GaugeSnapshot
import io.prometheus.metrics.model.snapshots.HistogramSnapshot
import io.prometheus.metrics.model.snapshots.MetricSnapshot
import io.prometheus.metrics.model.snapshots.MetricSnapshots
import java.io.OutputStream
import java.util.function.Predicate

// A PrometheusRegistry served by the agent in-process (MetricsSource.of): each scrape gets the registry's metrics in
// the format it accepts, Prometheus's text format, OpenMetrics, or protobuf, which carries its native histograms, with
// names escaped as it asks (see write, below), and only the families it names, when it names any. Which of them it
// serves is as the client's own scrape handler has it, so moving an app's registry from a URL target to source() serves
// no more and no fewer: those the client's io.prometheus.exporter.filter [settings] let through, which the app may have
// set to keep a family from Prometheus. A source of the default registry leaves out the agent metrics while an agent
// collects them, which puts them there: they're served at the agent's proxy path (agentMetricsAt), or on its metrics
// port, so each series is served once.
internal class RegistryMetricsSource(
  private val registry: PrometheusRegistry,
  settings: ExporterFilterProperties = PrometheusProperties.get().exporterFilterProperties,
) : MetricsSource {
  private val formats = ExpositionFormats.init()
  private val exposed: Predicate<String>? = exposedBy(settings)

  override fun write(
    accept: String,
    names: Set<String>,
    out: OutputStream,
  ): String {
    val withoutAgent = registry === PrometheusRegistry.defaultRegistry && AgentMetrics.isCollected

    // The registry tests a family's two names, its Prometheus name and its exposition name, and takes the family when
    // either passes. Both of an agent family's names are the agent's, so neither passes.
    val notAgents = Predicate<String> { !AgentMetrics.isAgentFamily(it) }.takeIf { withoutAgent }
    val served = listOfNotNull(exposed, namedBy(names), notAgents).reduceOrNull(Predicate<String>::and)

    return formats.write(accept, out, if (served == null) registry.scrape() else registry.scrape(served))
  }

  private companion object {
    // The families [settings] let an exporter serve, or null while none is set
    fun exposedBy(settings: ExporterFilterProperties): Predicate<String>? =
      settings.run {
        val rules = [allowedMetricNames, excludedMetricNames, allowedMetricNamePrefixes, excludedMetricNamePrefixes]
        if (rules.all { it == null })
          null
        else
          MetricNameFilter.builder()
            .nameMustBeEqualTo(allowedMetricNames)
            .nameMustNotBeEqualTo(excludedMetricNames)
            .nameMustStartWith(allowedMetricNamePrefixes)
            .nameMustNotStartWith(excludedMetricNamePrefixes)
            .build()
      }
  }
}

// The families a scrape asks for by [names], its name[] parameters, or null for all of them. As the client has it, a
// name takes the family it starts with, so a series' name takes its family: orders_total the counter orders, and
// latency_seconds_bucket the histogram latency_seconds.
private fun namedBy(names: Set<String>): Predicate<String>? =
  if (names.isEmpty()) null else MetricNameFilter.builder().nameMustBeEqualTo(names).build()

// The agent's own metrics, served in-process at the proxy path agent.metrics.proxyPath gives them (agentMetricsAt
// sets it): the agent families in the default registry, with only the series of the agent launched as [launchId],
// since every agent in the JVM shares them. An embedded agent's path has nothing else: its JVM's metrics are its
// host's, which the host's own path carries. A standalone agent's JVM is its own, so its path, while [standalone],
// serves the rest of the default registry too, as its metrics port does: the JVM metric groups its agent.metrics
// settings turn on. The client's filter settings, the host's for its own metrics, don't reach either: agent.metrics
// says what an agent serves.
internal class AgentMetricsSource(
  private val standalone: () -> Boolean = { false },
  private val launchId: () -> String,
) : MetricsSource {
  private val formats = ExpositionFormats.init()

  override fun write(
    accept: String,
    names: Set<String>,
    out: OutputStream,
  ): String {
    val launch = launchId()
    val withJvm = standalone()
    val named = namedBy(names)
    val snapshots =
      PrometheusRegistry.defaultRegistry
        .scrape { name -> (withJvm || AgentMetrics.isAgentFamily(name)) && (named == null || named.test(name)) }
        .mapNotNull { if (AgentMetrics.isAgentFamily(it.metadata.prometheusName)) it.seriesOf(launch) else it }
    return formats.write(accept, out, MetricSnapshots(snapshots))
  }

  private companion object {
    // The family with only the series labeled with [launchId], or null when it has none.
    fun MetricSnapshot.seriesOf(launchId: String): MetricSnapshot? {
      fun DataPointSnapshot.isOf() = labels.get(LAUNCH_ID) == launchId
      val own =
        when (this) {
          is CounterSnapshot -> CounterSnapshot(metadata, dataPoints.filter { it.isOf() })

          is GaugeSnapshot -> GaugeSnapshot(metadata, dataPoints.filter { it.isOf() })

          is HistogramSnapshot -> HistogramSnapshot(isGaugeHistogram, metadata, dataPoints.filter { it.isOf() })

          // The agent metrics are counters, gauges, and histograms; a family of another type is kept whole
          else -> this
        }
      return own.takeIf { it.dataPoints.isNotEmpty() }
    }
  }
}

// Writes [snapshots] to [out] in the format [accept] allows, and returns its content type. Names are escaped as
// [accept] asks, as the client's own scrape handler escapes them: Prometheus 3 offers escaping=allow-utf-8, and gets a
// name outside the legacy character set, such as http.server.duration, as it is. Written without a scheme, which is
// underscore escaping, the name came out http_server_duration, so moving an app's registry from a URL target to
// source() renamed its series (December 16 review, #39). EscapingScheme.fromAcceptHeader and the three-argument write
// are in the oldest client the agent runs on, 1.7.0 (RuntimeLibraries.MIN_PROMETHEUS_CLIENT).
//
// An app may leave out prometheus-metrics-exposition-formats, the client's module that writes protobuf. findWriter
// picks protobuf's writer by the header alone, and it then throws, so [accept] is read again without protobuf, for the
// text format it takes next.
private fun ExpositionFormats.write(
  accept: String,
  out: OutputStream,
  snapshots: MetricSnapshots,
): String {
  val writer = findWriter(accept)
  if (!writer.isAvailable)
    return write(AgentHttpService.textOnlyAccept(accept), out, snapshots)
  writer.write(out, snapshots, EscapingScheme.fromAcceptHeader(accept))
  return writer.contentType
}
