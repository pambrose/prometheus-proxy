package io.prometheus.harness.support

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.agent.EmbeddedAgentInfo
import io.prometheus.agent.MetricsSource
import io.prometheus.agent.embeddedAgent
import io.prometheus.common.Exposition.PROTOBUF_MEDIA_TYPE
import io.prometheus.metrics.expositionformats.PrometheusProtobufWriter
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What an agent under test connects to and serves, in terms every implementation of the agent has, whatever its
 * language. `docs/AGENT_PROTOCOL.md` gives the flags and variables an external one is started with for each.
 *
 * @param proxy the proxy's endpoints, separated by commas, in the order the agent fails over through them
 * @param bodies what the agent serves at each path
 * @param protobufBodies what the agent serves at each path in protobuf, to a scrape that asks for it, and nothing to
 *   one that doesn't
 * @param slowPath a path whose metrics take longer to collect than any scrape waits
 * @param failingPath a path whose metrics can't be collected
 * @param echoPath a path that serves what the scrape asked for, as that document describes
 * @param labels every path's labels
 */
internal data class AgentSettings(
  val proxy: String,
  val name: String = "conformance-agent",
  val bodies: Map<String, String> = emptyMap(),
  val protobufBodies: Map<String, ByteArray> = emptyMap(),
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
internal abstract class AgentUnderTest {
  private var stopped = false

  /** Where the agent logs, for a failure's message. */
  abstract val log: String

  /** How the agent ended, once it has, or null while it runs. */
  protected abstract fun ended(): String?

  /** Stops the agent and waits for it to end, for [STOP_LIMIT] at most. */
  protected abstract fun shutDown()

  /** Throws an [AgentEndedException] if the agent ended by itself: whatever it meets, it runs until it's stopped. */
  fun checkRunning() {
    if (!stopped)
      ended()?.let { throw AgentEndedException("The agent ended by itself: $it") }
  }

  /** Stops the agent, as its host does, and waits for it to end, after [checkRunning]. A second call does nothing. */
  fun stop() {
    if (stopped)
      return
    checkRunning()
    stopped = true
    shutDown()
  }

  companion object {
    private const val PROTOBUF = "protobuf"
    private const val NOTICES = "notices"
    private val CAN_LEAVE_OUT = listOf(PROTOBUF, NOTICES)

    // Set from the conformanceAgent Gradle property (build.gradle.kts)
    private val program: String? = System.getProperty("conformanceAgent")?.ifBlank { null }

    // What the program leaves out, as an agent may, which -PconformanceLeavesOut lists, separated by commas
    private val leftOut: List<String> =
      System.getProperty("conformanceLeavesOut").orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }
        .onEach { require(it in CAN_LEAVE_OUT) { "conformanceLeavesOut has $it, which isn't one of $CAN_LEAVE_OUT" } }

    /** Whether the program leaves protobuf out. */
    val leavesOutProtobuf: Boolean = PROTOBUF in leftOut

    /** Whether the program leaves path takeover notices out. */
    val leavesOutNotices: Boolean = NOTICES in leftOut

    fun start(settings: AgentSettings): AgentUnderTest =
      if (program == null) JvmAgent(settings) else ExternalAgent(program, settings)

    /** How long an agent may take to stop, which `docs/AGENT_PROTOCOL.md` gives. */
    val STOP_LIMIT = 10.seconds
  }
}

/** An agent under test that ended by itself, which waiting can't put right. */
internal class AgentEndedException(
  message: String,
) : IllegalStateException(message)

// The JVM's agent, embedded in the test's JVM. Its pause between attempts to connect is shorter than its default, which
// only makes a case shorter: each case waits long enough for an agent at the defaults. Its retries of a refused path
// keep theirs, 10 seconds at first, so a case that has a freed path served sooner shows that the proxy's notice did it.
private class JvmAgent(
  settings: AgentSettings,
) : AgentUnderTest() {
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
      settings.protobufBodies.forEach { (path, body) -> source(path, settings.labels, protobufSource(body)) }
      settings.echoPath?.also { source(it, settings.labels, textSource(::echoOf)) }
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
    }.start(logBanner = false)

  override fun ended() = if (agent.isRunning) null else "${agent.failure}"

  override fun shutDown() = agent.shutdown()

  // The metric the echo path serves: the scrape's Accept header and its name[] parameters
  private fun echoOf(
    accept: String,
    names: Set<String>,
  ): String {
    val escaped = accept.replace("\\", "\\\\").replace("\"", "\\\"")
    return """conformance_request{accept="$escaped",names="${names.sorted().joinToString(",")}"} 1""" + "\n"
  }

  private fun textSource(body: (accept: String, names: Set<String>) -> String) =
    MetricsSource { accept, names, out ->
      out.write(body(accept, names).toByteArray())
      ""
    }

  private fun protobufSource(body: ByteArray) =
    MetricsSource { accept, _, out ->
      if (PROTOBUF_MEDIA_TYPE in accept) {
        out.write(body)
        PrometheusProtobufWriter.CONTENT_TYPE
      } else {
        ""
      }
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
) : AgentUnderTest() {
  private val dir = File(REPORT_DIR, "${settings.name}-${STARTED.incrementAndGet()}").apply { mkdirs() }
  private val logFile = File(dir, "agent.log")
  private val process: Process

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
        settings.protobufBodies.forEach { (path, body) ->
          val file = File(dir, "$path.pb").apply { writeBytes(body) }
          addAll(["--protobuf", "$path=${file.absolutePath}"])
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

  override fun ended() = if (process.isAlive) null else "it exited with ${process.exitValue()}; its log is $logFile"

  // SIGTERM, as a container's platform stops it
  override fun shutDown() {
    process.destroy()
    if (!process.waitFor(STOP_LIMIT.inWholeSeconds, TimeUnit.SECONDS)) {
      process.destroyForcibly().waitFor()
      error("The agent hadn't exited $STOP_LIMIT after SIGTERM; its log is $logFile")
    }
    check(process.exitValue() == 0) { "The agent exited with ${process.exitValue()}; its log is $logFile" }
  }

  companion object {
    private val logger = logger {}
    private val STARTED = AtomicInteger()
    private const val REPORT_DIR = "build/reports/conformance"
  }
}
