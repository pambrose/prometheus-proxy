@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The test JVM's side of an agent farm ([AgentFarm]): the process, the commands it's sent on its stdin, and the replies
 * it answers with on its stdout. Anything else the farm prints there, and its stderr, where it logs, goes to [log].
 * One command at a time: each waits for its reply.
 */
class FarmProcess internal constructor(
  val index: Int,
  val port: Int,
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

  val pid: Long get() = process.pid()

  val isAlive: Boolean get() = process.isAlive

  /** The CPU time the farm's JVM has used, as it reports it; null if it can't. */
  fun cpu(): Duration? = runCatching { send(FarmCommand.Cpu, CPU_TIMEOUT).trim().toLong().nanoseconds }.getOrNull()

  /** Sends [command] and returns what the farm's `ok` reply says it did; throws on an `err` reply or none. */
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

  internal fun awaitReply(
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

  /** Has the farm stop its agents and exit, and kills it if it doesn't within a few seconds. */
  override fun close() {
    if (process.isAlive) runCatching { send(FarmCommand.Quit, QUIT_TIMEOUT) }
    runCatching { writer.close() }
    if (!process.waitFor(EXIT_WAIT_SECS, TimeUnit.SECONDS))
      process.destroyForcibly().waitFor(EXIT_WAIT_SECS, TimeUnit.SECONDS)
  }

  companion object {
    private const val OK = "ok"
    private const val MAIN = "io.prometheus.load.support.AgentFarm"
    private val READY_TIMEOUT = 60.seconds
    private val QUIT_TIMEOUT = 60.seconds
    private val CPU_TIMEOUT = 10.seconds

    // Long enough for a farm recording with LOAD_JFR to write its recording as it exits.
    private const val EXIT_WAIT_SECS = 60L

    /**
     * Starts farm [index], its target server on [port], its agents connecting to [proxyEndpoint], recording it in
     * `farm-<index>.jfr` when [record] is set.
     */
    fun launch(
      index: Int,
      port: Int,
      proxyEndpoint: String,
      heap: String,
      reportDir: File,
      logback: File,
      record: Boolean = false,
    ): FarmProcess {
      val log = File(reportDir, "farm-$index.log")
      val command =
        listOf(ChildJvm.java, "-Xmx$heap") +
          ChildJvm.commonArgs(logback, File(reportDir, "farm-$index.jfr").takeIf { record }) +
          listOf("-cp", ChildJvm.classpath, MAIN, "$port", proxyEndpoint)
      val process =
        ProcessBuilder(command)
          .redirectError(ProcessBuilder.Redirect.appendTo(log))
          .start()
      val farm = FarmProcess(index, port, process, log)
      runCatching { farm.awaitReply(FarmCommand.READY, READY_TIMEOUT) }.onFailure {
        farm.close()
        throw IllegalStateException("farm $index didn't start: ${it.message}", it)
      }
      return farm
    }
  }
}
