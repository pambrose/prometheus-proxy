@file:JvmName("AgentFarm")
@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import io.ktor.http.ContentType
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.prometheus.agent.EmbeddedAgentInfo
import io.prometheus.agent.MetricsSource
import io.prometheus.agent.embeddedAgent
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.shownSummary
import io.prometheus.common.startAndAwaitReady
import io.prometheus.metrics.expositionformats.PrometheusTextFormatWriter
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.BufferedReader
import java.io.PrintStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds

/**
 * An agent farm: a JVM that runs many embedded agents, each started with the public `embeddedAgent { }` API as an app
 * embedding the agent starts one, and one synthetic target server they all scrape. The load harness launches one per
 * [LoadProfile.agentsPerFarm] agents, with the test JVM's classpath, and drives it with [FarmCommand]s on its stdin.
 * It exits when its stdin closes, so it never outlives the test JVM that launched it.
 *
 * Arguments: the target server's port, and the proxy's agent endpoint (`host:port`).
 */
fun main(args: Array<String>) {
  require(args.size == 2) { "usage: AgentFarm <target port> <proxy host:port>" }
  Farm(targetPort = args[0].toInt(), proxyEndpoint = args[1]).use { it.serve(System.`in`.bufferedReader(), System.out) }
  exitProcess(0)
}

/** The names, URLs, and bodies of the farms' targets, which the test JVM builds its scrapes and checks from. */
object FarmTargets {
  const val CONTENT_TYPE: String = PrometheusTextFormatWriter.CONTENT_TYPE

  fun agentName(agent: Int) = "load-agent-$agent"

  fun pathName(
    agent: Int,
    path: Int,
  ) = "load_a${agent}_p$path"

  /** The line only this path's body holds, which the driver checks each 200 for. */
  fun sentinel(
    agent: Int,
    path: Int,
  ) = """load_sentinel{agent="$agent",path="$path"} 1"""

  fun targetPath(
    series: Int,
    agent: Int,
    path: Int,
  ) = "/t/$series/$agent/$path"

  /** [series] filler series, the same for every path of that size, ahead of the sentinel's family. */
  fun filler(series: Int): String =
    buildString {
      if (series > 0) {
        appendLine("# TYPE load_filler gauge")
        repeat(series) { appendLine("""load_filler{s="$it"} $it""") }
      }
      appendLine("# TYPE load_sentinel gauge")
    }

  fun body(
    filler: String,
    agent: Int,
    path: Int,
  ) = filler + sentinel(agent, path) + "\n"
}

internal class Farm(
  private val targetPort: Int,
  private val proxyEndpoint: String,
) : AutoCloseable {
  // An agent, with the command that started it, so a restart starts it again the same way.
  private class Running(
    val started: FarmCommand.Start,
    val info: EmbeddedAgentInfo,
  )

  private val targetBase = "http://$LOOPBACK_HOST:$targetPort"
  private val agents = ConcurrentHashMap<Int, Running>()
  private val fillers = ConcurrentHashMap<Int, String>()

  @Volatile
  private var delayMillis = 0L

  // Starts and stops agents several at a time, as each start and stop waits on the agent's own service.
  private val pool = Executors.newFixedThreadPool(LIFECYCLE_THREADS)

  private val server =
    embeddedServer(CIO, port = targetPort, host = LOOPBACK_HOST) {
      routing {
        get("/t/{series}/{agent}/{path}") {
          val series = call.parameters["series"]?.toIntOrNull() ?: 0
          val agent = call.parameters["agent"]?.toIntOrNull() ?: -1
          val path = call.parameters["path"]?.toIntOrNull() ?: -1
          delayMillis.takeIf { it > 0 }?.let { delay(it.milliseconds) }
          call.respondText(body(series, agent, path), ContentType.parse(FarmTargets.CONTENT_TYPE))
        }
      }
    }

  fun serve(
    input: BufferedReader,
    out: PrintStream,
  ) {
    runBlocking { server.startAndAwaitReady() }
    out.println(FarmCommand.ok(FarmCommand.READY))
    out.flush()
    for (line in input.lineSequence().filterNot { it.isBlank() }) {
      val command = runCatching { FarmCommand.parse(line) }
      val reply =
        command.fold(
          onSuccess = {
            runCatching { handle(it) }
              .fold({ detail -> FarmCommand.ok(it.verb, detail) }, { e -> FarmCommand.err(it.verb, e.shownSummary) })
          },
          onFailure = { FarmCommand.err(line.trim().substringBefore(' '), it.shownSummary) },
        )
      out.println(reply)
      out.flush()
      if (command.getOrNull() == FarmCommand.Quit) break
    }
  }

  // Does what [command] says, and returns what its ok reply carries: the CPU time for Cpu, nothing for the rest.
  private fun handle(command: FarmCommand): String {
    when (command) {
      is FarmCommand.Start -> {
        inParallel((command.first until command.first + command.count).toList()) { start(it, command) }
      }

      is FarmCommand.Stop -> {
        inParallel(command.agents) { stop(it) }
      }

      is FarmCommand.Restart -> {
        inParallel(command.agents) { agent ->
          val running = requireNotNull(agents[agent]) { "agent $agent isn't running" }
          stop(agent)
          start(agent, running.started)
        }
      }

      is FarmCommand.Delay -> {
        delayMillis = command.millis
      }

      FarmCommand.Cpu -> {
        return "${ChildJvm.ownCpu().inWholeNanoseconds}"
      }

      FarmCommand.Held -> {
        throw UnsupportedOperationException("a JVM farm doesn't say what it holds")
      }

      FarmCommand.StopAll, FarmCommand.Quit -> {
        stopAll()
      }
    }
    return ""
  }

  private fun start(
    agent: Int,
    command: FarmCommand.Start,
  ) {
    require(!agents.containsKey(agent)) { "agent $agent is already running" }
    val config =
      embeddedAgent {
        name = FarmTargets.agentName(agent)
        proxy = proxyEndpoint
        repeat(command.paths) { p ->
          val proxyPath = FarmTargets.pathName(agent, p)
          when (command.targets) {
            TargetMode.SOURCE -> source(proxyPath, inProcessSource(command.series, agent, p))
            TargetMode.HTTP -> path(proxyPath, targetBase + FarmTargets.targetPath(command.series, agent, p))
          }
        }
        setting("http.maxConcurrentClients", command.concurrency)
      }
    agents[agent] = Running(command, config.start(logBanner = false))
  }

  private fun stop(agent: Int) {
    agents.remove(agent)?.info?.shutdown()
  }

  private fun stopAll() = inParallel(agents.keys.toList()) { stop(it) }

  // A path served in-process, as an app's registry is: the same body as the target server's, after the same delay.
  private fun inProcessSource(
    series: Int,
    agent: Int,
    path: Int,
  ) = MetricsSource { _, _, out ->
    delayMillis.takeIf { it > 0 }?.let { Thread.sleep(it) }
    out.write(body(series, agent, path).toByteArray())
    FarmTargets.CONTENT_TYPE
  }

  private fun body(
    series: Int,
    agent: Int,
    path: Int,
  ) = FarmTargets.body(fillers.computeIfAbsent(series) { FarmTargets.filler(it) }, agent, path)

  // Runs [action] on each of [items] on the pool, and throws the first failure once all have ended.
  private fun <T> inParallel(
    items: List<T>,
    action: (T) -> Unit,
  ) {
    val failures = items.map { item -> pool.submit { action(item) } }.mapNotNull { future ->
      try {
        future.get()
        null
      } catch (e: ExecutionException) {
        e.cause ?: e
      }
    }
    if (failures.isNotEmpty())
      throw IllegalStateException("${failures.size} of ${items.size} failed; first: ${failures.first().shownSummary}")
  }

  override fun close() {
    runCatching { stopAll() }
    server.stop(SERVER_GRACE_MILLIS, SERVER_TIMEOUT_MILLIS)
    pool.shutdownNow()
    pool.awaitTermination(SERVER_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
  }

  private companion object {
    const val LIFECYCLE_THREADS = 16
    const val SERVER_GRACE_MILLIS = 100L
    const val SERVER_TIMEOUT_MILLIS = 2_000L
  }
}
