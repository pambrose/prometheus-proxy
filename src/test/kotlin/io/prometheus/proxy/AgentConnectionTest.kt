@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.prometheus.Proxy
import kotlinx.coroutines.Job
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

// When a connect on a connection a reverse proxy kept open gets a new context, and when it gets the one there is.
// SharedConnectionTest makes the calls that lead there over a real gRPC server.
class AgentConnectionTest : StringSpec() {
  private val clock = TestTimeSource()
  private val manager = AgentContextManager(isTestMode = true)
  private val proxy =
    mockk<Proxy>(relaxed = true) {
      every { agentContextManager } returns manager
      every { maxAgentInactivity } returns MAX_QUIET
      every { removeAgentContextIfCurrent(any(), any()) } answers {
        manager.removeFromContextManagerIfCurrent(firstArg(), secondArg())
      }
    }

  private fun connection() = AgentConnection(proxy, "remote-addr", clock)

  // Connects once more, and says whether that gave the connection a new context.
  private fun AgentConnection.renews(): Boolean {
    val before = agentContext
    agentForConnect()
    if (agentContext === before)
      return false
    manager.getAgentContext(before.agentId).shouldBeNull()
    before.isValid() shouldBe false
    // As when an agent's connection closes, which this one's did, at the reverse proxy
    verify { proxy.removeAgentContextIfCurrent(before, RemovalReason.TERMINATION) }
    agentContext.agentId shouldNotBe before.agentId
    agentContext.remoteAddr shouldBe before.remoteAddr
    agentContext.announced shouldBe true
    manager.getAgentContext(agentContext.agentId) shouldBeSameInstanceAs agentContext
    return true
  }

  init {
    "a connection's first connect should get the context the connection opened with, however late" {
      val connection = connection()
      clock += 1000.seconds
      connection.renews() shouldBe false
      connection.agentContext.announced shouldBe false
    }

    "a connect should get a new context once the connection's was evicted, though no agent had used it" {
      val connection = connection()
      manager.removeFromContextManager(connection.agentContext.agentId, RemovalReason.EVICTION)
      connection.renews() shouldBe true
      connection.renews() shouldBe false
    }

    "a connect should get a new context once the agent's request stream has ended, and not before" {
      val connection = connection()
      val hold = connection.agentContext.hold
      val stream = Job()
      hold.register("", "launch-1") shouldBe true
      hold.streamOpened(stream)
      connection.renews() shouldBe false

      hold.streamEnded(stream)
      connection.renews() shouldBe true
    }

    // One that stops there leaves no stream to end
    "a connect should get a new context 10 seconds after the last call of an agent that opened no request stream" {
      val connection = connection()
      connection.agentContext.hold.register("", "launch-1") shouldBe true
      clock += 9.seconds
      connection.agentContext.markActivityTime(false)
      clock += 10.seconds
      connection.renews() shouldBe false
      clock += 1.milliseconds
      connection.renews() shouldBe true
    }

    "a connect should get a new context once an agent whose stream is open has been quiet long enough to evict" {
      val connection = connection()
      connection.agentContext.hold.register("", "launch-1") shouldBe true
      connection.agentContext.hold.streamOpened(Job())
      clock += MAX_QUIET
      connection.renews() shouldBe false
      clock += 1.milliseconds
      connection.renews() shouldBe true
    }

    // Nothing would remove it, since the connection's end already has
    "a connect that comes as its connection closes should get no new context" {
      val connection = connection()
      val context = connection.agentContext
      connection.close() shouldBeSameInstanceAs context
      manager.removeFromContextManager(context.agentId, RemovalReason.TERMINATION)
      connection.renews() shouldBe false
      manager.getAgentContext(context.agentId).shouldBeNull()
    }
  }

  companion object {
    private val MAX_QUIET = 60.seconds
  }
}
