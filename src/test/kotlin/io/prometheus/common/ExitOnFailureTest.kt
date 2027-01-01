@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import com.google.common.util.concurrent.MoreExecutors.directExecutor
import com.google.common.util.concurrent.Service
import com.pambrose.common.concurrent.GenericExecutionThreadService
import com.pambrose.common.dsl.GuavaDsl.serviceListener
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockkConstructor
import io.prometheus.Agent
import io.prometheus.Proxy
import io.prometheus.agent.EndpointFailover
import io.prometheus.common.TestPorts.EXIT_ON_FAILURE_AGENT_PORT
import io.prometheus.common.TestPorts.EXIT_ON_FAILURE_HTTP_PORT
import io.prometheus.proxy.ProxyPathManager
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempFile

class ExitOnFailureTest : StringSpec() {
  init {
    // A main() that waited for the service to end would wake up before the service's own listener had logged why, and
    // could end the process first, so the exit has to come after the listeners added before it.
    "a service that fails while it runs should exit with status 1, once its earlier listeners are done" {
      val events = CopyOnWriteArrayList<String>()
      val service = TestService(run = { throw StackOverflowError("test") }, shutDown = { events += "shut down" })
      service.addListener(
        serviceListener {
          failed { _, e ->
            Thread.sleep(SLOW_LISTENER_MILLIS)
            events += "logged ${e.message}"
          }
        },
        directExecutor(),
      )
      val exited = CountDownLatch(1)
      service.exitOnFailure {
        events += "exit $it"
        exited.countDown()
      }

      service.startAsync()

      exited.await(WAIT_SECS, TimeUnit.SECONDS).shouldBeTrue()
      events shouldBe ["shut down", "logged test", "exit 1"]
    }

    // main() throws the failure of a start, and the status of a stop is the signal's that asked for it
    "a service that fails to start, fails as it stops, or stops should leave the status alone" {
      val exits = CopyOnWriteArrayList<Int>()
      val unstarted = TestService(startUp = { error("port taken") })
      val unstopped = TestService(run = { stopAsked.await() }, shutDown = { error("stuck") })
      val stopped = TestService(run = { stopAsked.await() })
      [unstarted, unstopped, stopped].forEach { service -> service.exitOnFailure { exits += it } }

      shouldThrow<IllegalStateException> { unstarted.startSync() }
      unstopped.startSync()
      shouldThrow<IllegalStateException> { unstopped.stopSync() }
      stopped.startSync()
      stopped.stopSync()

      [unstarted, unstopped, stopped].map { it.state() } shouldBe
        [Service.State.FAILED, Service.State.FAILED, Service.State.TERMINATED]
      exits.shouldBeEmpty()
    }

    // The fat JARs' launchers, each in a JVM of its own, with a part of the service made to overflow the stack once it
    // runs. The JVM ended with status 0, which Restart=on-failure and Docker's on-failure policy leave stopped.
    "a standalone agent or proxy that a JVM Error stops should log it and end its process with status 1" {
      FatalErrorMain.ROLES.forEach { role ->
        val (status, output) = runMain("$role launcher fails")
        withClue("$role: $output") {
          status shouldBe 1
          output shouldContain "Failed on RUNNING ${role.replaceFirstChar { it.uppercase() }}{"
          output shouldContain "java.lang.StackOverflowError: test"
        }
      }
    }

    // The JVM's own status for SIGTERM, which the docs' systemd unit counts as a clean stop
    "a standalone agent or proxy that a signal stops should keep the signal's status" {
      FatalErrorMain.ROLES.forEach { role ->
        val running = "Running ${role.replaceFirstChar { it.uppercase() }}{"
        val (status, output) = runMain("$role launcher runs", stopOnceLogged = running)
        withClue("$role: $output") { status shouldBe SIGTERM_STATUS }
      }
    }

    // Agent.main and Proxy.main are public: an app that calls one goes on, whatever becomes of its agent or proxy
    "an app that calls Agent.main or Proxy.main should go on once its agent or proxy has failed" {
      FatalErrorMain.ROLES.forEach { role ->
        val (status, output) = runMain("$role app fails")
        withClue("$role: $output") {
          output shouldContain "java.lang.StackOverflowError: test"
          output shouldContain FatalErrorMain.APP_LINE
          status shouldBe 0
        }
      }
    }
  }

  private class TestService(
    private val startUp: () -> Unit = {},
    private val run: TestService.() -> Unit = {},
    private val shutDown: () -> Unit = {},
  ) : GenericExecutionThreadService() {
    val stopAsked = CountDownLatch(1)

    override fun startUp() = startUp.invoke()

    override fun run() = run.invoke(this)

    override fun shutDown() = shutDown.invoke()

    override fun triggerShutdown() = stopAsked.countDown()
  }

  // Runs FatalErrorMain with [args] in a JVM of its own, sending it SIGTERM once it has printed [stopOnceLogged], and
  // returns its status and what it printed.
  private fun runMain(
    args: String,
    stopOnceLogged: String? = null,
  ): Pair<Int, String> {
    val java = File(File(System.getProperty("java.home"), "bin"), "java").path
    val output = createTempFile("exit-on-failure", ".log").toFile()
    val process =
      ProcessBuilder(
        [java, "-XX:+EnableDynamicAgentLoading", "-cp", System.getProperty("java.class.path")] +
          FatalErrorMain::class.java.name + args.split(" "),
      )
        .redirectErrorStream(true)
        .redirectOutput(output)
        .start()
    try {
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECS)
      if (stopOnceLogged != null) {
        while (process.isAlive && stopOnceLogged !in output.readText() && System.nanoTime() < deadline) {
          Thread.sleep(POLL_MILLIS)
        }
        process.destroy()
      }
      withClue({ "Still running: ${output.readText()}" }) {
        process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS).shouldBeTrue()
      }
      return process.exitValue() to output.readText()
    } finally {
      process.destroyForcibly().waitFor()
      output.delete()
    }
  }

  companion object {
    private const val SLOW_LISTENER_MILLIS = 200L
    private const val POLL_MILLIS = 50L

    // Generous: a fork pays for a JVM's start, and MockK's, on a cold CI machine.
    private const val WAIT_SECS = 90L

    // 128 and SIGTERM's 15
    private const val SIGTERM_STATUS = 143
  }
}

// The main class of ExitOnFailureTest's forked JVMs. Its arguments name what it runs (agent or proxy), how (through the
// fat JAR's launcher, or as an app that calls its public main()), and whether that fails, which it does only once
// main() has returned, as it does with the agent or proxy running.
internal object FatalErrorMain {
  val ROLES = ["agent", "proxy"]
  const val APP_LINE = "The app goes on"

  // Any config: a standalone agent needs one
  private const val CONFIG = "config/test-configs/junit-test.conf"

  private val mainReturned = CountDownLatch(1)

  @JvmStatic
  fun main(args: Array<String>) {
    val (role, how, outcome) = args
    val isAgent = role == "agent"
    if (outcome == "fails")
      failOnceRunning(isAgent)

    val agentArgs = arrayOf("--proxy", "$LOOPBACK_HOST:$EXIT_ON_FAILURE_AGENT_PORT", "--config", CONFIG)
    val proxyArgs = arrayOf("--port", "$EXIT_ON_FAILURE_HTTP_PORT", "--agent_port", "$EXIT_ON_FAILURE_AGENT_PORT")
    when {
      how == "launcher" && isAgent -> io.prometheus.agent.main(agentArgs)
      how == "launcher" -> io.prometheus.proxy.main(proxyArgs)
      isAgent -> Agent.main(agentArgs)
      else -> Proxy.main(proxyArgs)
    }
    val serviceThread = if (isAgent) "Agent " else "Proxy"
    val serviceThreads = Thread.getAllStackTraces().keys.filter { it.name.startsWith(serviceThread) }
    mainReturned.countDown()

    if (how == "app") {
      // They end once the service has failed and told its listeners
      check(serviceThreads.isNotEmpty())
      serviceThreads.forEach { it.join() }
      println(APP_LINE)
    }
  }

  // The first thing each service's run() calls overflows the stack
  private fun failOnceRunning(isAgent: Boolean) {
    if (isAgent) {
      mockkConstructor(EndpointFailover::class)
      every { anyConstructed<EndpointFailover>().beforeAttempt(any()) } answers { overflow() }
    } else {
      mockkConstructor(ProxyPathManager::class)
      every { anyConstructed<ProxyPathManager>().tellOfFreedPaths() } answers { overflow() }
    }
  }

  private fun overflow(): Nothing {
    mainReturned.await()
    throw StackOverflowError("test")
  }
}
