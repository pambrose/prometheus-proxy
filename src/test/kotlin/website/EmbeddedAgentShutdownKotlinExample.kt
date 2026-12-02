package website

// The Embedded Agent page's program that runs until it's stopped, as a queue consumer does: the hook that has SIGTERM
// stop its work first, and its agent after it. Worker, below the snippet, is a stand-in for the program's work.

// --8<-- [start:embedded-kotlin-shutdown]
import io.prometheus.agent.embeddedAgent
import kotlin.time.Duration.Companion.seconds

fun main(args: Array<String>) {
  val worker = Worker(args)

  // On SIGTERM, the JVM runs its shutdown hooks, then exits without returning from main. This one has the worker
  // finish what it's doing, then waits for main to return, by which time use { } has stopped the agent. It waits 25
  // seconds at most, short of the 30 Kubernetes gives a pod to stop. Once it's added, don't call exitProcess() in main:
  // exitProcess() waits for the hooks, and this one would wait for main until its time is up.
  val mainThread = Thread.currentThread()
  Runtime.getRuntime().addShutdownHook(
    Thread {
      worker.stop()
      mainThread.join(25000)
    },
  )

  embeddedAgent {
    // The agent's settings
    fromEnvironment()
    // Its stop, as use { } ends, fits inside the hook's 25 seconds
    stopTimeout = 20.seconds
  }.startIfConfigured().use { worker.run() }
}
// --8<-- [end:embedded-kotlin-shutdown]

// A stand-in for the program's work, which runs until it's stopped.
class Worker(
  val args: Array<String>,
) {
  // Does the work, until stop()
  fun run() = Unit

  // Has run() return once the work in hand is done
  fun stop() = Unit
}
