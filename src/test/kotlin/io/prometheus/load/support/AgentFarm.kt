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
import kotlinx.coroutines.delay
import java.io.BufferedReader
import java.io.PrintStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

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
  const val LOOPBACK = "127.0.0.1"
  const val CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8"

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

/** What a farm runs one agent with, kept so a restart starts it again the same way. */
data class FarmAgentSpec(
  val index: Int,
  val paths: Int,
  val series: Int,
  val concurrency: Int,
  val inProcess: Boolean,
)

internal class Farm(
  private val targetPort: Int,
  private val proxyEndpoint: String,
) : AutoCloseable {
  private class Running(
    val spec: FarmAgentSpec,
    val info: EmbeddedAgentInfo,
  )

  private val agents = ConcurrentHashMap<Int, Running>()
  private val fillers = ConcurrentHashMap<Int, String>()

  @Volatile
  private var delayMillis = 0L

  // Starts and stops agents several at a time, as each start and stop waits on the agent's own service.
  private val pool = Executors.newFixedThreadPool(LIFECYCLE_THREADS)

  private val server =
    embeddedServer(CIO, port = targetPort, host = FarmTargets.LOOPBACK) {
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
    server.start(wait = false)
    out.println(FarmCommand.ok(FarmCommand.READY))
    out.flush()
    for (line in input.lineSequence().filterNot { it.isBlank() }) {
      val command = runCatching { FarmCommand.parse(line) }
      val reply =
        command.fold(
          onSuccess = { runCatching { handle(it) }.getOrElse { e -> FarmCommand.err(it.verb, describe(e)) } },
          onFailure = { FarmCommand.err(line.trim().substringBefore(' '), describe(it)) },
        )
      out.println(reply)
      out.flush()
      if (command.getOrNull() == FarmCommand.Quit) break
    }
  }

  private fun handle(command: FarmCommand): String =
    when (command) {
      is FarmCommand.Start -> {
        val specs =
          (command.first until command.first + command.count).map {
            FarmAgentSpec(it, command.paths, command.series, command.concurrency, command.inProcess)
          }
        val took = timed { inParallel(specs) { start(it) } }
        FarmCommand.ok(command.verb, "${specs.size} $took")
      }

      is FarmCommand.Stop -> {
        val took = timed { inParallel(command.agents) { stop(it) } }
        FarmCommand.ok(command.verb, "${command.agents.size} $took")
      }

      is FarmCommand.Restart -> {
        val took =
          timed {
            inParallel(command.agents) { agent ->
              val running = requireNotNull(agents[agent]) { "agent $agent isn't running" }
              stop(agent)
              start(running.spec)
            }
          }
        FarmCommand.ok(command.verb, "${command.agents.size} $took")
      }

      is FarmCommand.Delay -> {
        delayMillis = command.millis
        FarmCommand.ok(command.verb, "${command.millis}")
      }

      FarmCommand.Cpu -> {
        FarmCommand.ok(command.verb, "${ChildJvm.ownCpu().inWholeNanoseconds}")
      }

      FarmCommand.StopAll, FarmCommand.Quit -> {
        val all = agents.keys.toList()
        val took = timed { inParallel(all) { stop(it) } }
        FarmCommand.ok(command.verb, "${all.size} $took")
      }
    }

  private fun start(spec: FarmAgentSpec) {
    require(!agents.containsKey(spec.index)) { "agent ${spec.index} is already running" }
    val config =
      embeddedAgent {
        name = FarmTargets.agentName(spec.index)
        proxy = proxyEndpoint
        repeat(spec.paths) { p ->
          val proxyPath = FarmTargets.pathName(spec.index, p)
          if (spec.inProcess)
            source(proxyPath, inProcessSource(spec, p))
          else
            path(
              proxyPath,
              "http://${FarmTargets.LOOPBACK}:$targetPort${FarmTargets.targetPath(spec.series, spec.index, p)}",
            )
        }
        setting("http.maxConcurrentClients", spec.concurrency)
      }
    agents[spec.index] = Running(spec, config.start(logBanner = false))
  }

  private fun stop(agent: Int) {
    agents.remove(agent)?.info?.shutdown()
  }

  // A path served in-process, as an app's registry is: the same body as the target server's, after the same delay.
  private fun inProcessSource(
    spec: FarmAgentSpec,
    path: Int,
  ) = MetricsSource { _, _, out ->
    delayMillis.takeIf { it > 0 }?.let { Thread.sleep(it) }
    out.write(body(spec.series, spec.index, path).toByteArray())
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
      throw IllegalStateException("${failures.size} of ${items.size} failed; first: ${describe(failures.first())}")
  }

  private fun timed(block: () -> Unit): Long {
    val started = TimeSource.Monotonic.markNow()
    block()
    return started.elapsedNow().inWholeMilliseconds
  }

  override fun close() {
    runCatching { inParallel(agents.keys.toList()) { stop(it) } }
    server.stop(SERVER_GRACE_MILLIS, SERVER_TIMEOUT_MILLIS)
    pool.shutdownNow()
    pool.awaitTermination(SERVER_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
  }

  private companion object {
    const val LIFECYCLE_THREADS = 16
    const val SERVER_GRACE_MILLIS = 100L
    const val SERVER_TIMEOUT_MILLIS = 2_000L

    fun describe(e: Throwable) = "${e::class.simpleName}: ${e.message}"
  }
}
