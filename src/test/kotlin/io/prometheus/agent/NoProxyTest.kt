@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.prometheus.common.TestPorts.PROXY_AGENT_PORT
import io.prometheus.common.Utils.HostPort
import java.io.File

// NO_PROXY as Go's programs read it, PushProx and vmagent among them, so one value means the same to the agent. The Go
// and Rust agents' tests read the same table, so it means the same to all three.
class NoProxyTest : StringSpec() {
  init {
    "NO_PROXY should be read as the table every agent's tests read says" {
      val rows = File(TABLE).readLines().filterNot { it.isEmpty() || it.startsWith("#") }
      rows.shouldNotBeEmpty()
      assertSoftly {
        rows.forEach { row ->
          withClue(row) {
            val (list, host, way) = row.split('|').map { it.trim() }
            val noProxy = NoProxy(list.replace("\\n", "\n").replace("\\r", "\r"))
            (if (noProxy.covers(HostPort(host, PROXY_AGENT_PORT))) "direct" else "proxied") shouldBe way
          }
        }
      }
    }
  }

  private companion object {
    private const val TABLE = "go/agent/testdata/no_proxy.txt"
  }
}
