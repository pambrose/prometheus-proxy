package io.prometheus.agent.ktor

import io.ktor.server.config.ApplicationConfig
import io.prometheus.agent.EmbeddedAgentConfig
import io.prometheus.common.ConfigLoadException
import io.prometheus.metrics.model.registry.PrometheusRegistry
import kotlin.time.Duration.Companion.seconds

// How long the app's disposal waits for the agent's stop unless the file or an agent block says otherwise: as long as
// Spring waits for a lifecycle phase to stop, and the Spring Boot starter's default
private const val DEFAULT_STOP_TIMEOUT_SECONDS = 30

/**
 * Marks the [PrometheusProxyAgent] plugin's install block and its [agent][PrometheusProxyAgentConfig.agent] blocks as
 * one DSL, so inside `agent { }` only the [EmbeddedAgentConfig.Builder]'s members can be called without a receiver.
 * Without it, `path = "my_app_metrics"` or `registry = appRegistry` in an `agent { }` block compiled, and set the
 * install block's property after the plugin had read it, so the agent served no registry, and said nothing. To read
 * one of the install block's properties there on purpose, name its receiver: `this@install.required`.
 */
@DslMarker
@Target(AnnotationTarget.CLASS, AnnotationTarget.TYPE)
annotation class PrometheusProxyAgentDsl

/**
 * The [PrometheusProxyAgent] plugin's settings. Each starts from the `prometheus-proxy.agent` section of the app's
 * configuration file, in HOCON or YAML, when it has one, and the install block can change it: the block runs after
 * the file is read, so a setting it makes takes precedence, but not over a `settings.<key>` key, which takes
 * precedence over the builder's methods, as anything `setting()` sets does: change one of those with `setting()` and
 * its key. An app started with `embeddedServer` and no file has only the block's.
 *
 * The file's section takes the Spring Boot starter's property names: `proxy`, `token`, `tls`, `trust-certificate`,
 * `authority`, `client-certificate`, `client-key`, `name`, `consolidated`, `metrics-port`, `metrics-proxy-path`,
 * `metrics-proxy-path-labels`, `dashboard.port`, `dashboard.host`, `dashboard.username`, `dashboard.password`, `paths`
 * (a list of targets, each with `path`, `url`, `username`, `password`, and `labels`), `stop-timeout` (the builder's
 * `stopTimeout`, a number of seconds or a duration such as `10s` or `PT10S`, 30 seconds unless the file or an [agent]
 * block sets another), and `settings`, any other agent setting by its key; and [enabled], [required], [path], and
 * [labels] here. A blank value counts as unset, as an unset environment variable gives. A boolean, such as `tls`,
 * takes `true` or `false`, or `yes`, `on`, `no`, or `off`, as HOCON's do, in any case. A value the plugin can't read,
 * such as `labels` that aren't a section, or one the builder rejects, such as a `paths` entry without a `url`, fails
 * the agent's start, which tells the [agent] blocks' `onFailure` handlers, and fails the app's start only for a
 * [required] agent; an [enabled] or [required] it can't read fails the plugin's install, since they decide whether the
 * agent starts.
 */
@PrometheusProxyAgentDsl
class PrometheusProxyAgentConfig internal constructor(
  file: ApplicationConfig,
) {
  private val fileSettings = FileSettings(file).also { it.warnAboutUnknownKeys() }

  // What reading the file's path or labels threw, which applyTo throws as the agent starts. They're read here, so the
  // install block sees the file's, but a malformed one, such as labels that aren't a section, would otherwise throw
  // out of install(), before the block runs, whether the agent is enabled or required, and tell no onFailure handler
  // (November 26 review, #24). It fails the agent's start instead, as any other value in the file it can't read does.
  private var unreadable: Exception? = null

  /** Whether to run the agent at all; it also needs a proxy. The file's `enabled`; true by default. */
  var enabled: Boolean = fileSettings.boolean("enabled") ?: true

  /**
   * Whether the app fails to start when the agent can't, or has no proxy, rather than running without it. The file's
   * `required`; false by default.
   */
  var required: Boolean = fileSettings.boolean("required") ?: false

  /**
   * The registry the agent serves at [path], read in-process for each scrape, in the format Prometheus asks for:
   * Micrometer's `PrometheusMeterRegistry.prometheusRegistry`, or the Prometheus Java client's own
   * `PrometheusRegistry.defaultRegistry`. Without one, the agent serves only the paths the file's `paths` and [agent]
   * add.
   */
  var registry: PrometheusRegistry? = null

  /**
   * The proxy's path the [registry]'s metrics are served at, such as `my_app_metrics`; required with a registry, since
   * two apps that defaulted to the same path would take it from each other. The file's `path`.
   */
  var path: String? = fromFile(default = null) { fileSettings.string("path") }

  /** The labels of [path], in the proxy's service discovery. The file's `labels`. */
  var labels: Map<String, String> = fromFile(default = emptyMap()) { fileSettings.stringMap("labels") }

  private val agentBlocks = mutableListOf<EmbeddedAgentConfig.Builder.() -> Unit>()

  /**
   * Makes the rest of the agent's settings in code, with [EmbeddedAgentConfig.Builder], such as its proxy, token, and
   * certificates, read from wherever the app keeps them: [fromEnvironment][EmbeddedAgentConfig.Builder.fromEnvironment]
   * reads them from `PROMETHEUS_PROXY` and the like. It runs after the file's settings are applied, so a builder
   * method it calls replaces what the file set, but not a `settings.<key>` key: that's a `setting()`, which takes
   * precedence over the builder's methods whatever their order. To change one, call `setting()` with its key. Called
   * more than once, each block runs, in turn.
   *
   * Only the builder's members can be called in the block without a receiver ([PrometheusProxyAgentDsl]): this
   * config's, such as [path] and [registry], are read before it runs, so one set there would do nothing.
   */
  fun agent(block: @PrometheusProxyAgentDsl EmbeddedAgentConfig.Builder.() -> Unit) {
    agentBlocks += block
  }

  // The settings the agent starts with, as applyTo makes them
  internal fun builder(): EmbeddedAgentConfig.Builder = EmbeddedAgentConfig.builder().also(::applyTo)

  // Makes the settings the agent starts with in [builder]: the plugin's stop timeout, the file's, then the registry at
  // its path, then each agent block. Read as the agent starts, so a file value that isn't valid fails the start, as a
  // setting the agent rejects does. The blocks add the app's onFailure handlers, so each one runs even after a step
  // that failed, the file's or a block's, and the first failure is thrown once they all have, for the plugin to tell
  // them of it (EmbeddedAgentConfig.Builder.reportFailure).
  internal fun applyTo(builder: EmbeddedAgentConfig.Builder) {
    var failure = attempt { applyFile(builder) }
    agentBlocks.forEach { block ->
      val thrown = attempt { builder.block() }
      if (failure == null) failure = thrown
    }
    failure?.also { throw it }
  }

  // The plugin's stop timeout, the file's settings, then the registry at its path, which the file's path or the
  // install block's gives
  private fun applyFile(builder: EmbeddedAgentConfig.Builder) {
    builder.stopTimeout = DEFAULT_STOP_TIMEOUT_SECONDS.seconds
    fileSettings.applyTo(builder)
    unreadable?.also { throw it }
    registry?.also { registry ->
      val servedAt = path
      if (servedAt.isNullOrBlank())
        throw ConfigLoadException("prometheus-proxy.agent.path is required to serve a registry")
      builder.source(path = servedAt, labels = labels, registry = registry)
    }
  }

  // The file's value, as [read] gives it, or [default] when it can't be read, the first such failure kept for applyTo
  private fun <T> fromFile(
    default: T,
    read: () -> T,
  ): T {
    var value = default
    val thrown = attempt { value = read() }
    if (unreadable == null) unreadable = thrown
    return value
  }

  // What [step] threw, or null. Kotlin can throw a checked exception undeclared, so Exception is caught, not only
  // RuntimeException.
  @Suppress("TooGenericExceptionCaught")
  private fun attempt(step: () -> Unit): Exception? =
    try {
      step()
      null
    } catch (e: Exception) {
      e
    }
}
