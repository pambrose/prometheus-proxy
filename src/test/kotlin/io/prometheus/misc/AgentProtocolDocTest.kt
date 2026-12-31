@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import com.google.common.base.CaseFormat
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.prometheus.agent.AgentPathManager.Companion.RETRYABLE_CAUSES
import io.prometheus.agent.MAX_ASKED_AT_ONCE
import io.prometheus.common.GrpcConstants.MAX_INBOUND_MESSAGE_BYTES
import io.prometheus.harness.support.AgentUnderTest
import io.prometheus.proxy.ConnectionHold
import io.prometheus.proxy.ProxyGrpcService.Companion.MAX_CALLS_PER_CONNECTION
import io.prometheus.proxy.ProxyGrpcService.Companion.MAX_RST_FRAMES_PER_WINDOW
import io.prometheus.proxy.ProxyGrpcService.Companion.RST_FRAMES_WINDOW_SECS
import java.io.File

// docs/AGENT_PROTOCOL.md is what an agent in another language is written from, so a rule it gives that the code no
// longer follows fails there, not here: a retryable cause it left out would never be retried by such an agent, so the
// Go and Rust agents' are checked too. The settings' defaults it gives are checked by WebsiteConfigKeysTest, and the
// rest by AgentConformanceTest.
class AgentProtocolDocTest : StringSpec() {
  private val doc by lazy { File("docs/AGENT_PROTOCOL.md").readText() }

  init {
    "the causes the protocol says to retry should be the ones the agent does" {
      val row = doc.lines().single { it.endsWith("| Yes |") }
      WebsitePages.inlineCodeIn(row) shouldBe RETRYABLE_CAUSES.map { it.name }
    }

    "the causes the protocol says to retry should be the ones the Go agent does" {
      val isRetryable =
        File("go/agent/paths.go").readText().substringAfter("func isRetryable(").substringBefore("return true")
      val causes = Regex("""pb\.PathRejectionCause_(\w+)""").findAll(isRetryable).map { it.groupValues[1] }.toList()
      causes shouldBe RETRYABLE_CAUSES.map { it.name }
    }

    "the causes the protocol says to retry should be the ones the Rust agent does" {
      val isRetryable =
        File("rust/src/paths.rs").readText().substringAfter("fn is_retryable(").substringBefore("\n}")
      val causes = Regex("""PathRejectionCause::([A-Z]\w+)""").findAll(isRetryable).map { it.groupValues[1] }
      // prost names a cause HeldByAnotherAgent for HELD_BY_ANOTHER_AGENT
      val names = causes.map { CaseFormat.UPPER_CAMEL.to(CaseFormat.UPPER_UNDERSCORE, it) }.toList()
      names shouldBe RETRYABLE_CAUSES.map { it.name }
    }

    "the protocol should give how many paths each agent asks for at once" {
      doc shouldContain "ask for up to $MAX_ASKED_AT_ONCE at once"
      File("go/agent/paths.go").readText() shouldContain "const maxAskedAtOnce = $MAX_ASKED_AT_ONCE\n"
      File("rust/src/paths.rs").readText() shouldContain "const MAX_ASKED_AT_ONCE: usize = $MAX_ASKED_AT_ONCE;"
    }

    "the protocol should give the limits every proxy has" {
      doc shouldContain "| Largest message | ${MAX_INBOUND_MESSAGE_BYTES / MIB} MiB |"
      doc shouldContain "| Open calls on a connection | $MAX_CALLS_PER_CONNECTION |"
      doc shouldContain
        "| Stream resets on a connection | $MAX_RST_FRAMES_PER_WINDOW in $RST_FRAMES_WINDOW_SECS seconds |"
    }

    "the protocol should give how long an agent may take to open its request stream" {
      doc shouldContain "${ConnectionHold.STREAM_WAIT.inWholeSeconds} seconds after an agent's last call without it"
    }

    "the protocol should give the time the conformance suite allows a program to exit" {
      doc shouldContain "within ${AgentUnderTest.STOP_LIMIT.inWholeSeconds} seconds"
    }
  }

  companion object {
    private const val MIB = 1024 * 1024
  }
}
