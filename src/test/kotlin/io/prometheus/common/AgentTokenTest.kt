@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

// AgentToken, which reads a token for the proxy and the agent alike.
class AgentTokenTest : StringSpec() {
  init {
    "the line breaks at a token's end are dropped, and no others" {
      ["$TOKEN\n", "$TOKEN\r\n", "$TOKEN\r", "$TOKEN\n\r\n\n"].forEach { AgentToken.of(SETTING, it) shouldBe TOKEN }
      ["", "\n", "\r\n\n"].forEach { AgentToken.of(SETTING, it) shouldBe "" }
    }

    // Each connects to a proxy given the same token, a space at either end included, so none may be changed or refused
    "a token a gRPC header can carry is kept as it is" {
      val printable = (' '..'~').joinToString("")
      [TOKEN, printable, " $TOKEN", "$TOKEN ", " ", "a b", "dG9rZW4=="].forEach {
        AgentToken.of(SETTING, it) shouldBe it
      }
      AgentToken.of(SETTING, "$TOKEN \n") shouldBe "$TOKEN "
    }

    // gRPC drops a header with the first ones in it, and sends the last ones as '?', so no agent could connect with one
    "a token with any other character is refused, naming the setting and not the token" {
      listOf('\n', '\r', '\t', '\u0000', '\u001f', '\u007f', '\u00a0', 'é', '\u2028', '\ufeff').forEach { char ->
        ["${char}tok-7q", "tok${char}7q", "tok-7q$char\u0001"].forEach { token ->
          withClue("U+%04X".format(char.code)) {
            val message = shouldThrow<IllegalArgumentException> { AgentToken.of(SETTING, token) }.message.orEmpty()
            message shouldContain SETTING
            message shouldNotContain "7q"
          }
        }
      }
      // A tab isn't a line break, and a line break with something after it isn't at the end
      ["$TOKEN\t", "$TOKEN\n ", "$TOKEN\t\n"].forEach {
        shouldThrow<IllegalArgumentException> { AgentToken.of(SETTING, it) }
      }
    }
  }

  companion object {
    private const val SETTING = "agent.agentToken"
    private const val TOKEN = "tok-3n7"
  }
}
