@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import com.sun.management.OperatingSystemMXBean
import jdk.jfr.Configuration
import jdk.jfr.Recording
import java.io.File
import java.lang.management.ManagementFactory
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

/** What the load harness's child JVMs, the proxy and the agent farms, are launched and measured with. */
object ChildJvm {
  /**
   * The test JVM's classpath, which the farms run with. Gradle launches the test worker with the whole test runtime
   * classpath, so it holds the agent, Kotest, and these support classes; a farm that can't find its main fails at once.
   */
  val classpath: String = System.getProperty("java.class.path")

  /**
   * The start of every child's command: the test JVM's own `java`, so the children run on the same JDK, with a [heap]
   * `-Xmx`, logging at WARN, to stderr, through [logback], and, given a [recording] file (`LOAD_JFR`), a Flight
   * Recorder recording at its profile settings, which samples where the threads spend their time and what they allocate
   * and wait on, written there as the JVM exits.
   */
  fun command(
    heap: String,
    logback: File,
    recording: File?,
  ): List<String> =
    listOfNotNull(
      tool("java"),
      "-Xmx$heap",
      "-Dlogback.configurationFile=${logback.absolutePath}",
      "-Dkotlin-logging.logStartupMessage=false",
      recording?.let { "-XX:StartFlightRecording=filename=${it.absolutePath},settings=profile,dumponexit=true" },
    )

  /**
   * A Logback config for the children: WARN and above, to stderr, which each child's launcher sends to its log file.
   * Never stdout: a farm answers its commands there.
   */
  fun writeLogbackConfig(dir: File): File =
    File(dir, "logback-load.xml").apply {
      writeText(
        """
        |<configuration>
        |  <appender name="STDERR" class="ch.qos.logback.core.ConsoleAppender">
        |    <target>System.err</target>
        |    <encoder><pattern>%d{HH:mm:ss.SSS} %-5level [%logger{24}] - %msg [%thread]%n</pattern></encoder>
        |  </appender>
        |  <root level="WARN"><appender-ref ref="STDERR"/></root>
        |</configuration>
        |
        """.trimMargin(),
      )
    }

  /**
   * The CPU time this JVM has used. Each process reads its own, the proxy in its `process_cpu_seconds_total` and a
   * farm in its reply to [FarmCommand.Cpu]: macOS doesn't tell one process another's, so `ProcessHandle`'s
   * `totalCpuDuration` is empty for a child there.
   */
  fun ownCpu(): Duration =
    (ManagementFactory.getOperatingSystemMXBean() as OperatingSystemMXBean).processCpuTime.nanoseconds

  /**
   * The cores the whole machine kept busy, every process's together, since this was last called: the JDK's
   * `getCpuLoad` reports the share of the machine busy since its previous call. The first call starts the window and
   * reads 0. Null when the JVM can't say. The run's own processes take part; what's left over is other work on the
   * machine (an IDE, another build), which a shared workstation's ceiling depends on as much as the proxy's.
   */
  fun machineBusyCores(): Double? {
    val bean = ManagementFactory.getOperatingSystemMXBean() as OperatingSystemMXBean
    return bean.cpuLoad.takeIf { it >= 0.0 }?.let { it * Runtime.getRuntime().availableProcessors() }
  }

  /**
   * The time this JVM's collectors have stopped it, every pause together, from their MXBeans: G1's three, whose
   * "G1 Concurrent GC" counts its Remark and Cleanup pauses, not the concurrent work, but leaving out ZGC's and
   * Shenandoah's "Cycles", whose time runs beside the application's threads (their "Pauses" count the stops).
   */
  fun ownGcPauses(): Duration =
    ManagementFactory
      .getGarbageCollectorMXBeans()
      .filterNot { "Cycles" in it.name }
      .sumOf { it.collectionTime.coerceAtLeast(0L) }
      .milliseconds

  /**
   * Starts a flight recording of this JVM, the driver's, at JFR's profile settings, as a child's `-XX` flag records
   * it: written to [file] when it's stopped, or as the JVM exits.
   */
  fun recordSelf(file: File): Recording =
    Recording(Configuration.getConfiguration("profile")).apply {
      destination = file.toPath()
      setDumpOnExit(true)
      start()
    }

  /** What the JDK's `jcmd` answers [command] with, asked of the JVM at [pid]. */
  fun jcmd(
    pid: Long,
    command: String,
  ): String = output(tool("jcmd"), "$pid", command)

  /** What [command] printed, its errors with the rest, trimmed; it throws, quoting that, when the command failed. */
  fun output(vararg command: String): String {
    val process = ProcessBuilder(*command).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText().trim()
    check(process.waitFor(OUTPUT_WAIT_SECS, TimeUnit.SECONDS) && process.exitValue() == 0) {
      "${command.joinToString(" ")} failed: $output"
    }
    return output
  }

  /** Waits for [process], which has been told to stop, to exit, and kills it when it hasn't within a minute. */
  fun awaitExit(process: Process) {
    if (!process.waitFor(EXIT_WAIT_SECS, TimeUnit.SECONDS))
      process.destroyForcibly().waitFor(EXIT_WAIT_SECS, TimeUnit.SECONDS)
  }

  /** The last lines of [log], to explain a child that failed. */
  fun tail(log: File): String =
    if (!log.exists())
      "(no log at $log)"
    else
      "last lines of ${log.name}:\n" + log.readLines().takeLast(TAIL_LINES).joinToString("\n")

  /** The ports of [ports] something already listens on. */
  fun portsInUse(ports: List<Int>): List<Int> =
    ports.filter { port ->
      runCatching { ServerSocket(port).close() }.isFailure
    }

  private fun tool(name: String) = File(System.getProperty("java.home"), "bin/$name").path

  private const val TAIL_LINES = 20
  private const val OUTPUT_WAIT_SECS = 30L

  // Long enough for a JVM recording with LOAD_JFR to write its recording as it exits.
  private const val EXIT_WAIT_SECS = 60L
}
