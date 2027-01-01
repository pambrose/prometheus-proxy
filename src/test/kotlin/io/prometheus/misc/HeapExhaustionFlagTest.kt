@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.string.shouldContain
import java.io.File

// An exhausted heap can leave a proxy or an agent running with nothing behind it, which no restart policy sees, so what
// runs one as a service has to give the JVM the flag that ends it. It isn't in JAVA_TOOL_OPTIONS, which the charts and
// users set to what they like.
class HeapExhaustionFlagTest : StringSpec() {
  init {
    "each command that runs the proxy or the agent as a service should end it once its heap runs out" {
      for ((file, start) in COMMANDS) {
        withClue(file) {
          val command = Regex("""(?ms)^ *${Regex.escape(start)}.*?-jar""").find(File(file).readText())?.value
          command.shouldNotBeNull() shouldContain "-XX:+ExitOnOutOfMemoryError"
        }
      }
    }
  }

  companion object {
    // Each file, and how the command in it starts.
    private val COMMANDS =
      mapOf(
        "etc/docker/proxy.Dockerfile" to "ENTRYPOINT [",
        "etc/docker/agent.Dockerfile" to "ENTRYPOINT [",
        "etc/homebrew/prometheus-proxy.rb" to "exec ",
        "etc/homebrew/prometheus-agent.rb" to "exec ",
        "website/prometheus-proxy/docs/production.md" to "ExecStart=",
      )
  }
}
