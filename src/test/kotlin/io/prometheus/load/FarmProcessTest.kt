@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.prometheus.common.TestPorts.LOAD_TARGET_BASE_PORT
import io.prometheus.load.support.AgentKind
import io.prometheus.load.support.ChildJvm
import io.prometheus.load.support.FarmCommand
import io.prometheus.load.support.FarmFootprint
import io.prometheus.load.support.FarmProcess
import io.prometheus.load.support.LoadProfile
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class FarmProcessTest : StringSpec() {
  init {
    "send should write the command and return what the farm's ok reply carries" {
      FakeFarm { line -> if (line.startsWith("start")) [FarmCommand.ok("start", "done")] else okTo(line) }.use { farm ->
        farmProcess(farm).use { process ->
          process.send(FarmCommand.Start(0, 5, 10, 100, 1), 5.seconds) shouldBe "done"
          farm.received.first() shouldBe "start 0 5 10 100 1 http"
        }
      }
    }

    "lines that aren't replies should go to the farm's log, not be taken for one" {
      val log = tempfile()
      FakeFarm { line -> ["Some library's banner", FarmCommand.ok(line.substringBefore(' '), "done")] }.use { farm ->
        farmProcess(farm, log = log).use { process ->
          process.send(FarmCommand.Delay(10), 5.seconds) shouldBe "done"
          eventually(5.seconds) { log.readText() shouldContain "Some library's banner" }
        }
      }
    }

    "an err reply should throw, with the farm's reason" {
      FakeFarm { line ->
        if (line.startsWith("stop ")) [FarmCommand.err("stop", "agent 9 isn't running")] else okTo(line)
      }.use { farm ->
        farmProcess(farm).use { process ->
          shouldThrow<IllegalStateException> { process.send(FarmCommand.Stop([9]), 5.seconds) }.message shouldContain
            "agent 9 isn't running"
        }
      }
    }

    "a farm that doesn't answer in time should fail the command, naming it" {
      FakeFarm { line -> if (line.startsWith("delay")) [] else okTo(line) }.use { farm ->
        farmProcess(farm).use { process ->
          val thrown = shouldThrow<IllegalStateException> { process.send(FarmCommand.Delay(1), 200.milliseconds) }
          thrown.message shouldContain "didn't answer delay within 200ms"
        }
      }
    }

    "a reply to another command should fail, not be taken for this one's" {
      FakeFarm { line -> if (line.startsWith("restart")) [FarmCommand.ok("start", "1")] else okTo(line) }.use { farm ->
        farmProcess(farm).use { process ->
          shouldThrow<IllegalStateException> { process.send(FarmCommand.Restart([1]), 5.seconds) }.message shouldContain
            "answered restart with: ok start 1"
        }
      }
    }

    "cpu should read the farm's CPU time, and be null when the farm can't say" {
      FakeFarm { line -> if (line == "cpu") [FarmCommand.ok("cpu", "2500000000")] else okTo(line) }.use { farm ->
        farmProcess(farm).use { it.cpu() shouldBe 2.5.seconds }
      }
      FakeFarm { line -> if (line == "cpu") [FarmCommand.err("cpu", "no")] else okTo(line) }.use { farm ->
        farmProcess(farm).use { it.cpu().shouldBeNull() }
      }
    }

    "held should read a farm's tasks and heap" {
      FakeFarm { line -> if (line == "held") [FarmCommand.ok("held", "12 3456")] else okTo(line) }.use { farm ->
        farmProcess(farm).use { it.held() shouldBe FarmFootprint(tasks = 12, heapBytes = 3_456) }
      }
    }

    // A report can do without the CPU time, but a gate that skipped a farm it couldn't read would pass a leak.
    "held should throw for a farm that doesn't say what it holds" {
      [FarmCommand.err("held", "no"), FarmCommand.ok("held"), FarmCommand.ok("held", "12")].forEach { reply ->
        FakeFarm { line -> if (line == "held") [reply] else okTo(line) }.use { farm ->
          farmProcess(farm).use { process -> shouldThrow<IllegalStateException> { process.held() } }
        }
      }
    }

    "close should have a running farm quit, and wait for it to exit" {
      FakeFarm(::okTo).use { farm ->
        val process = mockProcess(farm)
        FarmProcess(0, process, tempfile()).close()
        eventually(5.seconds) { farm.received.toList() shouldBe listOf("quit") }
        verify { process.waitFor(any(), TimeUnit.SECONDS) }
        verify(exactly = 0) { process.destroyForcibly() }
      }
    }

    "a farm that has exited should fail a command, and close should kill nothing it can't" {
      FakeFarm(::okTo).use { farm ->
        val process = mockProcess(farm, alive = false)
        val farmProcess = FarmProcess(0, process, tempfile())
        shouldThrow<IllegalStateException> { farmProcess.send(FarmCommand.Cpu, 1.seconds) }.message shouldContain
          "has exited"
        farmProcess.close()
        farm.received.shouldBeEmpty()
      }
    }

    "a JVM farm should run with its heap, on a target port of its own, and record itself when told to" {
      val command = command(smoke)
      command shouldContain "-Xmx${smoke.farmHeap}"
      command.takeLast(5) shouldBe
        [
          "-cp",
          ChildJvm.classpath,
          "io.prometheus.load.support.AgentFarm",
          "${LOAD_TARGET_BASE_PORT + 2}",
          "127.0.0.1:1",
        ]
      command.none { "StartFlightRecording" in it } shouldBe true
      command(smoke.copy(recordJfr = true)).single { "StartFlightRecording" in it } shouldContain "farm-2.jfr"
    }

    "a Go or Rust farm should be given the proxy's endpoint alone, since it has no target server, heap, or recording" {
      val farm = tempfile()
      [AgentKind.GO, AgentKind.RUST].forEach { agent ->
        command(smoke.copy(agent = agent, recordJfr = true), farm) shouldBe [farm.path, "127.0.0.1:1"]
      }
    }

    "a Go or Rust farm that hasn't been built should fail, saying what builds it" {
      val missing = File(tempdir(), "loadfarm")
      [AgentKind.GO to "go", AgentKind.RUST to "rust"].forEach { (agent, word) ->
        shouldThrow<IllegalArgumentException> { command(smoke.copy(agent = agent), missing) }.message shouldContain
          "make load-tests LOAD_AGENT=$word"
      }
    }

    "a farm that won't exit should be killed" {
      FakeFarm(::okTo).use { farm ->
        val process = mockProcess(farm)
        every { process.waitFor(any(), any()) } returns false
        FarmProcess(0, process, tempfile()).close()
        verify { process.destroyForcibly() }
      }
    }
  }

  private val smoke = LoadProfile.PROFILES.getValue("smoke")

  private fun command(
    profile: LoadProfile,
    program: File? = profile.agent.program,
  ) = FarmProcess.command(
    index = 2,
    profile = profile,
    proxyEndpoint = "127.0.0.1:1",
    reportDir = tempdir(),
    logback = File("logback-load.xml"),
    program = program,
  )

  private fun farmProcess(
    farm: FakeFarm,
    log: File = tempfile(),
  ) = FarmProcess(0, mockProcess(farm), log)

  // A farm's process, its stdin and stdout the fake farm's pipes.
  private fun mockProcess(
    farm: FakeFarm,
    alive: Boolean = true,
  ): Process =
    mockk(relaxed = true) {
      every { inputStream } returns farm.stdout
      every { outputStream } returns farm.stdin
      every { isAlive } returns alive
      every { waitFor(any(), any()) } returns true
    }

  /**
   * The farm's side of the protocol, on a thread of its own: it records each command it's sent and answers with what
   * [answer] gives for it, which may be nothing, or lines that aren't replies.
   */
  private class FakeFarm(
    private val answer: (String) -> List<String>,
  ) : AutoCloseable {
    private val commands = PipedInputStream()
    private val replies = PipedOutputStream()
    val stdin = PipedOutputStream(commands)
    val stdout = PipedInputStream(replies, PIPE_BYTES)
    val received = CopyOnWriteArrayList<String>()

    private val worker =
      thread(isDaemon = true, name = "fake-farm") {
        runCatching {
          commands.bufferedReader().forEachLine { line ->
            received += line
            answer(line).forEach { replies.write("$it\n".toByteArray()) }
            replies.flush()
          }
        }
      }

    override fun close() {
      runCatching { stdin.close() }
      worker.join(JOIN_MILLIS)
      runCatching { replies.close() }
    }
  }

  private companion object {
    const val PIPE_BYTES = 64 * 1024
    const val JOIN_MILLIS = 5_000L

    // The ok reply to [line]'s command.
    fun okTo(line: String) = [FarmCommand.ok(line.substringBefore(' '))]
  }
}
