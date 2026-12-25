@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

/**
 * The commands the test JVM sends an agent farm ([AgentFarm], or the Go agent's, `go/internal/loadfarm`) on its stdin,
 * one a line: a [verb], then its [args]. The farm answers each on its stdout with a line that starts with
 * [REPLY_PREFIX], then `ok <verb>`, with what [Cpu] and [Held] ask for, or `err <verb>` and why, so the reply can't be
 * mistaken for anything else a library prints there. The files in the Go farm's `testdata`, which FarmCommandTest and
 * its own tests read, keep the two sides alike.
 */
sealed class FarmCommand(
  val verb: String,
  private val args: List<Any> = [],
) {
  /** The line that sends this command, which [parse] reads back. */
  fun render(): String = (listOf(verb) + args).joinToString(" ")

  /** Starts agents [first] to [first] + [count] - 1, each serving [paths] paths of [series] series. */
  data class Start(
    val first: Int,
    val count: Int,
    val paths: Int,
    val series: Int,
    val concurrency: Int,
    val targets: TargetMode = TargetMode.HTTP,
  ) : FarmCommand(START, [first, count, paths, series, concurrency, targets.word])

  /** Stops [agents], each shut down as an app stops its embedded agent. */
  data class Stop(
    val agents: List<Int>,
  ) : FarmCommand(STOP, agents)

  /** Stops [agents] and starts each again with the same paths, at once: a rolling restart of part of the fleet. */
  data class Restart(
    val agents: List<Int>,
  ) : FarmCommand(RESTART, agents)

  /** Has every target answer after [millis], to make slow exporters. */
  data class Delay(
    val millis: Long,
  ) : FarmCommand(DELAY, [millis])

  /** Asks for the CPU time the farm's process has used, in nanoseconds, which its reply carries. */
  data object Cpu : FarmCommand(CPU)

  /** Asks for what a Go farm holds: its goroutines, then the bytes its heap holds after a GC. A JVM farm refuses it. */
  data object Held : FarmCommand(HELD)

  /** Stops every agent. */
  data object StopAll : FarmCommand(STOP_ALL)

  /** Stops every agent and exits, as the farm also does when its stdin closes. */
  data object Quit : FarmCommand(QUIT)

  companion object {
    const val REPLY_PREFIX = "LOADFARM "
    const val READY = "ready"
    private const val START = "start"
    private const val STOP = "stop"
    private const val RESTART = "restart"
    private const val DELAY = "delay"
    private const val STOP_ALL = "stopall"
    private const val CPU = "cpu"
    private const val HELD = "held"
    private const val QUIT = "quit"
    private const val START_ARGS = 6

    /** The command [line] holds. */
    fun parse(line: String): FarmCommand {
      val words = line.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
      require(words.isNotEmpty()) { "empty command" }
      val args = words.drop(1)
      return when (words.first()) {
        START -> {
          require(args.size == START_ARGS) { "start takes $START_ARGS arguments: $line" }
          val targets = requireNotNull(TargetMode.of(args.last())) { "start's target is http or source: $line" }
          val n = ints(args.dropLast(1), line)
          Start(n[0], n[1], n[2], n[3], n[4], targets)
        }

        STOP -> {
          Stop(agents(args, line))
        }

        RESTART -> {
          Restart(agents(args, line))
        }

        DELAY -> {
          Delay(requireNotNull(args.singleOrNull()?.toLongOrNull()?.takeIf { it >= 0 }) { "delay takes millis: $line" })
        }

        STOP_ALL -> {
          StopAll
        }

        CPU -> {
          Cpu
        }

        HELD -> {
          Held
        }

        QUIT -> {
          Quit
        }

        else -> {
          throw IllegalArgumentException("unknown command: $line")
        }
      }
    }

    private fun ints(
      words: List<String>,
      line: String,
    ): List<Int> =
      words.map { requireNotNull(it.toIntOrNull()?.takeIf { n -> n >= 0 }) { "not a count: $it in $line" } }

    private fun agents(
      words: List<String>,
      line: String,
    ): List<Int> = ints(words, line).also { require(it.isNotEmpty()) { "no agents: $line" } }

    fun ok(
      verb: String,
      detail: String = "",
    ) = "${REPLY_PREFIX}ok $verb${if (detail.isEmpty()) "" else " $detail"}"

    fun err(
      verb: String,
      why: String,
    ) = "${REPLY_PREFIX}err $verb ${why.replace('\n', ' ')}"
  }
}
