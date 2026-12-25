@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.prometheus.load.support.FarmCommand
import io.prometheus.load.support.TargetMode
import java.io.File

class FarmCommandTest : StringSpec() {
  init {
    "every command should parse back from the line it renders" {
      val commands =
        [
          FarmCommand.Start(first = 10, count = 5, paths = 20, series = 100, concurrency = 4),
          FarmCommand.Start(first = 0, count = 1, paths = 1, series = 0, concurrency = 1, TargetMode.SOURCE),
          FarmCommand.Stop([3, 1, 2]),
          FarmCommand.Restart([7]),
          FarmCommand.Delay(1_000),
          FarmCommand.Cpu,
          FarmCommand.Held,
          FarmCommand.StopAll,
          FarmCommand.Quit,
        ]
      commands.forEach { FarmCommand.parse(it.render()) shouldBe it }
    }

    // The Go farm (go/internal/loadfarm) takes these commands too, and its own tests read the same files.
    "the commands should be those the Go farm's tests parse" {
      val commands: List<FarmCommand> =
        [
          FarmCommand.Start(10, 5, 20, 100, 4, TargetMode.SOURCE),
          FarmCommand.Stop([3, 1, 2]),
          FarmCommand.Restart([7]),
          FarmCommand.Delay(1_000),
          FarmCommand.Cpu,
          FarmCommand.Held,
          FarmCommand.StopAll,
          FarmCommand.Quit,
        ]
      commands.map { it.render() } shouldBe File("$GO_FARM_TESTDATA/commands.txt").readLines()
    }

    "the replies should be those the Go farm writes" {
      listOf(
        FarmCommand.ok(FarmCommand.READY),
        FarmCommand.ok("start"),
        FarmCommand.ok("cpu", "2500000000"),
        FarmCommand.ok("held", "12 3456"),
        FarmCommand.err("restart", "agent 9\nisn't running"),
      ) shouldBe File("$GO_FARM_TESTDATA/replies.txt").readLines()
    }

    "a start should name how its targets are served" {
      FarmCommand.Start(0, 2, 3, 4, 1).render() shouldBe "start 0 2 3 4 1 http"
      FarmCommand.Start(0, 2, 3, 4, 1, TargetMode.SOURCE).render() shouldBe "start 0 2 3 4 1 source"
    }

    "parse should take extra whitespace around a command's words" {
      FarmCommand.parse("  stop   4  5 ") shouldBe FarmCommand.Stop([4, 5])
    }

    "parse should refuse a malformed command, saying what's wrong" {
      shouldThrow<IllegalArgumentException> { FarmCommand.parse("") }.message shouldContain "empty"
      shouldThrow<IllegalArgumentException> { FarmCommand.parse("launch 1") }.message shouldContain "unknown command"
      shouldThrow<IllegalArgumentException> { FarmCommand.parse("start 0 1 2 3 http") }.message shouldContain
        "6 arguments"
      shouldThrow<IllegalArgumentException> { FarmCommand.parse("start 0 1 2 3 4 ftp") }.message shouldContain
        "http or source"
      shouldThrow<IllegalArgumentException> { FarmCommand.parse("start 0 -1 2 3 4 http") }.message shouldContain
        "not a count"
      shouldThrow<IllegalArgumentException> { FarmCommand.parse("stop") }.message shouldContain "no agents"
      shouldThrow<IllegalArgumentException> { FarmCommand.parse("restart x") }.message shouldContain "not a count"
      shouldThrow<IllegalArgumentException> { FarmCommand.parse("delay") }.message shouldContain "millis"
      shouldThrow<IllegalArgumentException> { FarmCommand.parse("delay -5") }.message shouldContain "millis"
    }

    "a reply should carry the prefix, so nothing else a farm prints can pass for one" {
      FarmCommand.ok("start", "5 1.2s") shouldBe "${FarmCommand.REPLY_PREFIX}ok start 5 1.2s"
      FarmCommand.ok("ready") shouldBe "${FarmCommand.REPLY_PREFIX}ok ready"
      FarmCommand.err("stop", "agent 3\nisn't running").also {
        it shouldStartWith FarmCommand.REPLY_PREFIX
        it shouldBe "${FarmCommand.REPLY_PREFIX}err stop agent 3 isn't running"
      }
    }
  }

  private companion object {
    const val GO_FARM_TESTDATA = "go/internal/loadfarm/testdata"
  }
}
