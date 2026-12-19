@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

/**
 * The commands the test JVM sends an agent farm ([AgentFarm]) on its stdin, one a line. The farm answers each on its
 * stdout with a line that starts with [REPLY_PREFIX], then `ok <verb>` and what it did, or `err <verb>` and why, so the
 * reply can't be mistaken for anything else a library prints there.
 */
sealed interface FarmCommand {
  val verb: String

  fun render(): String

  /** Starts agents [first] to [first] + [count] - 1, each serving [paths] paths of [series] series. */
  data class Start(
    val first: Int,
    val count: Int,
    val paths: Int,
    val series: Int,
    val concurrency: Int,
    val inProcess: Boolean = false,
  ) : FarmCommand {
    override val verb get() = START

    override fun render() = "$START $first $count $paths $series $concurrency ${if (inProcess) SOURCE else HTTP}"
  }

  /** Stops [agents], each shut down as an app stops its embedded agent. */
  data class Stop(
    val agents: List<Int>,
  ) : FarmCommand {
    override val verb get() = STOP

    override fun render() = "$STOP ${agents.joinToString(" ")}"
  }

  /** Stops [agents] and starts each again with the same paths, at once: a rolling restart of part of the fleet. */
  data class Restart(
    val agents: List<Int>,
  ) : FarmCommand {
    override val verb get() = RESTART

    override fun render() = "$RESTART ${agents.joinToString(" ")}"
  }

  /** Has every target answer after [millis], to make slow exporters. */
  data class Delay(
    val millis: Long,
  ) : FarmCommand {
    override val verb get() = DELAY

    override fun render() = "$DELAY $millis"
  }

  /** Asks for the CPU time the farm's JVM has used, in nanoseconds, which its reply carries. */
  data object Cpu : FarmCommand {
    override val verb get() = CPU

    override fun render() = CPU
  }

  /** Stops every agent. */
  data object StopAll : FarmCommand {
    override val verb get() = STOP_ALL

    override fun render() = STOP_ALL
  }

  /** Stops every agent and exits, as the farm also does when its stdin closes. */
  data object Quit : FarmCommand {
    override val verb get() = QUIT

    override fun render() = QUIT
  }

  companion object {
    const val REPLY_PREFIX = "LOADFARM "
    const val READY = "ready"
    const val START = "start"
    const val STOP = "stop"
    const val RESTART = "restart"
    const val DELAY = "delay"
    const val STOP_ALL = "stopall"
    const val CPU = "cpu"
    const val QUIT = "quit"
    private const val HTTP = "http"
    private const val SOURCE = "source"
    private const val START_ARGS = 6

    /** The command [line] holds. */
    fun parse(line: String): FarmCommand {
      val words = line.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
      require(words.isNotEmpty()) { "empty command" }
      val args = words.drop(1)
      return when (words.first()) {
        START -> {
          require(args.size == START_ARGS) { "start takes $START_ARGS arguments: $line" }
          val target = args.last()
          require(target == HTTP || target == SOURCE) { "start's target is http or source: $line" }
          val n = ints(args.dropLast(1), line)
          Start(n[0], n[1], n[2], n[3], n[4], inProcess = target == SOURCE)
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
