@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import io.prometheus.common.TestPorts.LOAD_TARGET_BASE_PORT
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** What a Go farm holds with its agents stopped: its goroutines, and its heap after a GC. */
data class Held(
  val goroutines: Int,
  val heapBytes: Long,
)

/**
 * The test JVM's side of an agent farm ([AgentFarm], or the Go agent's, `go/internal/loadfarm`): the process, the
 * commands it's sent on its stdin, and the replies it answers with on its stdout. Anything else the farm prints there,
 * and its stderr, where it logs, goes to [log]. One command at a time: each waits for its reply.
 */
class FarmProcess internal constructor(
  private val index: Int,
  private val process: Process,
  private val log: File,
) : AutoCloseable {
  private val replies = LinkedBlockingQueue<String>()
  private val writer = process.outputStream.bufferedWriter()

  init {
    thread(isDaemon = true, name = "load-farm-$index-stdout") {
      runCatching {
        process.inputStream.bufferedReader().useLines { lines ->
          lines.forEach { line ->
            if (line.startsWith(FarmCommand.REPLY_PREFIX))
              replies.put(line.removePrefix(FarmCommand.REPLY_PREFIX))
            else
              log.appendText(line + "\n")
          }
        }
      }
    }
  }

  /** The CPU time the farm's process has used, as it reports it; null if it can't. */
  fun cpu(): Duration? = runCatching { send(FarmCommand.Cpu, CPU_TIMEOUT).toLong().nanoseconds }.getOrNull()

  /**
   * What the farm's process holds, which only a Go farm says. It throws where [cpu] returns null: a report can do
   * without a CPU time, but a gate that skipped a farm it couldn't read would pass a leak.
   */
  fun held(): Held {
    val reply = send(FarmCommand.Held, HELD_TIMEOUT)
    val words = reply.split(' ')
    val goroutines = words.first().toIntOrNull()
    val heapBytes = words.getOrNull(1)?.toLongOrNull()
    check(words.size == 2 && goroutines != null && heapBytes != null) {
      "farm $index didn't say what it holds: \"$reply\""
    }
    return Held(goroutines, heapBytes)
  }

  /** Sends [command] and returns what the farm's `ok` reply carries, if anything; throws on an `err` reply or none. */
  @Synchronized
  fun send(
    command: FarmCommand,
    timeout: Duration,
  ): String {
    check(process.isAlive) { "farm $index has exited; ${ChildJvm.tail(log)}" }
    writer.write(command.render())
    writer.newLine()
    writer.flush()
    return awaitReply(command.verb, timeout)
  }

  private fun awaitReply(
    verb: String,
    timeout: Duration,
  ): String {
    val reply =
      replies.poll(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        ?: error("farm $index didn't answer $verb within $timeout; ${ChildJvm.tail(log)}")
    val words = reply.split(' ', limit = 3)
    check(words.first() == OK && words.getOrNull(1) == verb) { "farm $index answered $verb with: $reply" }
    return words.getOrElse(2) { "" }
  }

  /** Has the farm stop its agents and exit, and kills it if it doesn't ([ChildJvm.awaitExit]). */
  override fun close() {
    if (process.isAlive) runCatching { send(FarmCommand.Quit, QUIT_TIMEOUT) }
    runCatching { writer.close() }
    ChildJvm.awaitExit(process)
  }

  companion object {
    private const val OK = "ok"
    private const val MAIN = "io.prometheus.load.support.AgentFarm"
    private val READY_TIMEOUT = 60.seconds
    private val QUIT_TIMEOUT = 60.seconds
    private val CPU_TIMEOUT = 10.seconds

    // The farm waits for its goroutines to settle, then collects its heap, before it answers.
    private val HELD_TIMEOUT = 30.seconds

    // The Go farm, which `make load-tests LOAD_AGENT=go` builds first.
    private val GO_FARM = File("build/go/loadfarm")

    /**
     * What runs farm [index] of [profile]'s agent, its agents connecting to [proxyEndpoint]: a JVM, its target server
     * on a port of its own, which records itself in `farm-<index>.jfr` when [LoadProfile.recordJfr] is set, or
     * [goFarm], which has none of those.
     */
    fun command(
      index: Int,
      profile: LoadProfile,
      proxyEndpoint: String,
      reportDir: File,
      logback: File,
      goFarm: File = GO_FARM,
    ): List<String> =
      when (profile.agent) {
        AgentKind.JVM -> {
          val recording = File(reportDir, "farm-$index.jfr").takeIf { profile.recordJfr }
          ChildJvm.command(profile.farmHeap, logback, recording) +
            listOf("-cp", ChildJvm.classpath, MAIN, "${LOAD_TARGET_BASE_PORT + index}", proxyEndpoint)
        }

        AgentKind.GO -> {
          require(goFarm.exists()) { "${goFarm.path} is missing; `make load-tests LOAD_AGENT=go` builds it first" }
          listOf(goFarm.path, proxyEndpoint)
        }
      }

    /** Starts the farm [command] gives, its log `farm-<index>.log` in [reportDir], and returns once it's ready. */
    fun launch(
      index: Int,
      profile: LoadProfile,
      proxyEndpoint: String,
      reportDir: File,
      logback: File,
    ): FarmProcess {
      val log = File(reportDir, "farm-$index.log")
      val process =
        ProcessBuilder(command(index, profile, proxyEndpoint, reportDir, logback))
          .redirectError(ProcessBuilder.Redirect.appendTo(log))
          .start()
      val farm = FarmProcess(index, process, log)
      runCatching { farm.awaitReply(FarmCommand.READY, READY_TIMEOUT) }.onFailure {
        farm.close()
        throw IllegalStateException("farm $index didn't start: ${it.message}", it)
      }
      return farm
    }
  }
}
