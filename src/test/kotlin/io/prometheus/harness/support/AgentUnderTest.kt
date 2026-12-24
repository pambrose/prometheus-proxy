package io.prometheus.harness.support

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.agent.EmbeddedAgentInfo
import io.prometheus.agent.MetricsSource
import io.prometheus.agent.embeddedAgent
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.minutes

/**
 * What an agent under test connects to and serves, in terms every implementation of the agent has, whatever its
 * language. `docs/AGENT_PROTOCOL.md` gives the flags and variables an external one is started with for each.
 *
 * @param proxy the proxy's endpoints, separated by commas, in the order the agent fails over through them
 * @param bodies what the agent serves at each path
 * @param slowPath a path whose metrics take longer to collect than any scrape waits
 * @param failingPath a path whose metrics can't be collected
 * @param echoPath a path that serves what the scrape asked for ([echoOf])
 * @param labels every path's labels
 */
internal data class AgentSettings(
  val proxy: String,
  val name: String = "conformance-agent",
  val bodies: Map<String, String> = emptyMap(),
  val slowPath: String? = null,
  val failingPath: String? = null,
  val echoPath: String? = null,
  val labels: Map<String, String> = emptyMap(),
  val token: String? = null,
  val trustPem: String? = null,
  val authority: String? = null,
  val clientCert: File? = null,
  val clientKey: File? = null,
  val consolidated: Boolean = false,
  val transportFilterDisabled: Boolean = false,
)

/**
 * An agent `AgentConformanceTest` runs against a real proxy: the JVM's own, or, with `-PconformanceAgent=<program>`, a
 * program that wraps another implementation of the agent.
 */
internal interface AgentUnderTest {
  /** Where the agent logs, for a failure's message. */
  val log: String

  /** Throws an [AgentEndedException] if the agent ended by itself: whatever it meets, it runs until it's stopped. */
  fun checkRunning()

  /** Stops the agent, as its host does, and waits for it to end, after [checkRunning]. A second call does nothing. */
  fun stop()

  companion object {
    // Set from the conformanceAgent Gradle property (build.gradle.kts)
    private val program: String? = System.getProperty("conformanceAgent")?.ifBlank { null }

    fun start(settings: AgentSettings): AgentUnderTest =
      if (program == null) JvmAgent(settings) else ExternalAgent(program, settings)

    /** The metric [AgentSettings.echoPath] serves: the scrape's `Accept` header and its `name[]` parameters. */
    fun echoOf(
      accept: String,
      names: Collection<String>,
    ): String {
      val escaped = accept.replace("\\", "\\\\").replace("\"", "\\\"")
      return """conformance_request{accept="$escaped",names="${names.sorted().joinToString(",")}"} 1""" + "\n"
    }
  }
}

/** An agent under test that ended by itself, which waiting can't put right. */
internal class AgentEndedException(
  message: String,
) : IllegalStateException(message)

// The JVM's agent, embedded in the test's JVM. Its retries are set shorter than its defaults, which only makes a case
// shorter: each case waits long enough for an agent at the defaults.
private class JvmAgent(
  settings: AgentSettings,
) : AgentUnderTest {
  override val log = "the test's own output"

  private val agent: EmbeddedAgentInfo =
    embeddedAgent {
      name = settings.name
      proxy = settings.proxy
      token = settings.token
      consolidated = settings.consolidated
      settings.trustPem?.also { trustCertificatePem(it, settings.authority) }
      if (settings.clientCert != null && settings.clientKey != null)
        clientCertificatePem(settings.clientCert.readText(), settings.clientKey.readText())

      settings.bodies.forEach { (path, body) -> source(path, settings.labels, textSource { _, _ -> body }) }
      settings.echoPath?.also { source(it, settings.labels, textSource(AgentUnderTest::echoOf)) }
      settings.failingPath?.also { path ->
        source(path, settings.labels, textSource { _, _ -> throw IOException("The metrics can't be collected") })
      }
      settings.slowPath?.also { path ->
        source(
          path,
          settings.labels,
          textSource { _, _ ->
            Thread.sleep(SLOW_COLLECT.inWholeMilliseconds)
            "slow_metric 1\n"
          },
        )
      }

      setting("transportFilterDisabled", settings.transportFilterDisabled)
      setting("http.maxConcurrentClients", 4)
      setting("internal.reconnectPauseSecs", 1)
      setting("internal.rejectedPathRetrySecs", 1)
      setting("internal.rejectedPathRetryMaxSecs", 2)
    }.start(logBanner = false)

  private var stopped = false

  override fun checkRunning() {
    if (!stopped && !agent.isRunning)
      throw AgentEndedException("The agent stopped by itself: ${agent.failure}")
  }

  override fun stop() {
    if (stopped)
      return
    checkRunning()
    stopped = true
    agent.shutdown()
  }

  private fun textSource(body: (accept: String, names: Set<String>) -> String) =
    MetricsSource { accept, names, out ->
      out.write(body(accept, names).toByteArray())
      ""
    }

  companion object {
    private val SLOW_COLLECT = 2.minutes
  }
}

// An agent run by a program of its own, which the settings reach as flags and variables. It logs to a file under
// build/reports/conformance.
private class ExternalAgent(
  program: String,
  settings: AgentSettings,
) : AgentUnderTest {
  private val dir = File(REPORT_DIR, "${settings.name}-${STARTED.incrementAndGet()}").apply { mkdirs() }
  private val logFile = File(dir, "agent.log")
  private val process: Process
  private var stopped = false

  override val log: String get() = logFile.path

  init {
    val command =
      buildList {
        add(File(program).absolutePath)
        addAll(["--name", settings.name])
        settings.bodies.forEach { (path, body) ->
          val file = File(dir, "$path.txt").apply { writeText(body) }
          addAll(["--path", "$path=${file.absolutePath}"])
        }
        settings.slowPath?.also { addAll(["--slow", it]) }
        settings.failingPath?.also { addAll(["--failing", it]) }
        settings.echoPath?.also { addAll(["--echo", it]) }
        settings.labels.forEach { (name, value) -> addAll(["--label", "$name=$value"]) }
        settings.clientCert?.also { addAll(["--client-cert", it.absolutePath]) }
        settings.clientKey?.also { addAll(["--client-key", it.absolutePath]) }
        if (settings.consolidated) add("--consolidated")
        if (settings.transportFilterDisabled) add("--transport-filter-disabled")
      }
    val variables =
      mapOf(
        "PROMETHEUS_PROXY" to settings.proxy,
        "PROMETHEUS_AGENT_TOKEN" to settings.token,
        "PROMETHEUS_PROXY_CERT" to settings.trustPem,
        "PROMETHEUS_PROXY_AUTHORITY" to settings.authority,
      )
    logger.info { "Starting $command, logging to $logFile" }
    process =
      ProcessBuilder(command)
        .redirectErrorStream(true)
        .redirectOutput(logFile)
        .apply { variables.forEach { (name, value) -> if (value != null) environment()[name] = value } }
        .start()
  }

  override fun checkRunning() {
    if (!stopped && !process.isAlive)
      throw AgentEndedException("The agent exited by itself, with ${process.exitValue()}; its log is $logFile")
  }

  // SIGTERM, as a container's platform stops it
  override fun stop() {
    if (stopped)
      return
    checkRunning()
    stopped = true
    process.destroy()
    if (!process.waitFor(EXIT_WAIT_SECS, TimeUnit.SECONDS)) {
      process.destroyForcibly().waitFor()
      error("The agent hadn't exited $EXIT_WAIT_SECS seconds after SIGTERM; its log is $logFile")
    }
    check(process.exitValue() == 0) { "The agent exited with ${process.exitValue()}; its log is $logFile" }
  }

  companion object {
    private val logger = logger {}
    private val STARTED = AtomicInteger()
    private const val REPORT_DIR = "build/reports/conformance"
    private const val EXIT_WAIT_SECS = 10L
  }
}
