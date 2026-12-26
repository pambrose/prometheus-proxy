@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import io.prometheus.common.TestPorts.LOAD_FARM_TEST_PORT
import io.prometheus.load.support.Farm
import io.prometheus.load.support.FarmCommand
import io.prometheus.load.support.FarmTargets
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers

class AgentFarmTest : StringSpec() {
  init {
    "a target's body should be its filler series, then its path's sentinel line" {
      val body = FarmTargets.body(FarmTargets.filler(3), agent = 7, path = 2)
      body.lines().filter { it.startsWith("load_filler{") } shouldHaveSize 3
      body shouldEndWith "${FarmTargets.sentinel(7, 2)}\n"
      FarmTargets.sentinel(7, 2) shouldBe """load_sentinel{agent="7",path="2"} 1"""
      FarmTargets.body(FarmTargets.filler(0), 0, 0) shouldStartWith "# TYPE load_sentinel gauge"
    }

    "a target's body should be the one the Go and Rust farms' tests hold them to" {
      FarmTargets.body(FarmTargets.filler(3), agent = 7, path = 2) shouldBe
        File("go/internal/loadfarm/testdata/body.txt").readText()
    }

    "names and paths should be unique to each agent's path" {
      FarmTargets.agentName(12) shouldBe "load-agent-12"
      FarmTargets.pathName(1, 23) shouldBe "load_a1_p23"
      FarmTargets.pathName(12, 3) shouldBe "load_a12_p3"
      FarmTargets.targetPath(100, 4, 5) shouldBe "/t/100/4/5"
    }

    "a farm should say it's ready, then answer every command it's sent until its input ends" {
      Farm(LOAD_FARM_TEST_PORT, "127.0.0.1:1").use { farm ->
        val replies = serve(farm, "delay 0", "", "cpu", "stop 5", "restart 5", "launch", "held", "stopall")
        replies.size shouldBe 8
        replies[0] shouldBe FarmCommand.ok(FarmCommand.READY)
        replies[1] shouldBe FarmCommand.ok("delay")
        replies[2] shouldStartWith "${FarmCommand.REPLY_PREFIX}ok cpu "
        replies[2].substringAfterLast(' ').toLong() shouldBeGreaterThan 0L
        replies[3] shouldBe FarmCommand.ok("stop")
        replies[4] shouldBe
          FarmCommand.err(
            "restart",
            "IllegalStateException: 1 of 1 failed; first: IllegalArgumentException: agent 5 isn't running",
          )
        replies[5] shouldBe FarmCommand.err("launch", "IllegalArgumentException: unknown command: launch")
        replies[6] shouldStartWith "${FarmCommand.REPLY_PREFIX}err held "
        replies[6] shouldContain "a JVM farm doesn't say"
        replies[7] shouldBe FarmCommand.ok("stopall")
      }
    }

    "a farm should stop reading at quit" {
      Farm(LOAD_FARM_TEST_PORT, "127.0.0.1:1").use { farm ->
        val replies = serve(farm, "quit", "cpu")
        replies.size shouldBe 2
        replies[1] shouldBe FarmCommand.ok("quit")
      }
    }

    "the target server should serve each path its own body, after the delay it's given" {
      Farm(LOAD_FARM_TEST_PORT, "127.0.0.1:1").use { farm ->
        serve(farm, "delay 300")
        val client = HttpClient.newHttpClient()
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$LOAD_FARM_TEST_PORT/t/5/3/4")).build()
        val started = System.nanoTime()
        val response = client.send(request, BodyHandlers.ofString())
        ((System.nanoTime() - started) / 1_000_000) shouldBeGreaterThanOrEqual 300L
        response.statusCode() shouldBe 200
        response.headers().firstValue("Content-Type").get() shouldContain "text/plain"
        response.body() shouldBe FarmTargets.body(FarmTargets.filler(5), 3, 4)
      }
    }
  }

  // Has [farm] serve [commands], one a line, and returns its replies, once its input has ended.
  private fun serve(
    farm: Farm,
    vararg commands: String,
  ): List<String> {
    val out = ByteArrayOutputStream()
    PrintStream(out, true).use { farm.serve(commands.joinToString("\n").reader().buffered(), it) }
    return out.toString().lines().filter { it.isNotEmpty() }
  }
}
