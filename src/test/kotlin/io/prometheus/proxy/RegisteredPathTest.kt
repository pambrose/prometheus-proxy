@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import io.prometheus.Proxy
import io.prometheus.proxy.ProxyPathManager.AgentContextInfo

/**
 * The one resolver of a scrape's path to the key it's registered under ([RegisteredPath], through
 * [ProxyPathManager.registeredPath]), which the scrape route and the dashboard's Scrape now call: the path as given,
 * then decoded once, and never losing a leading slash.
 */
class RegisteredPathTest : StringSpec() {
  private fun manager(): ProxyPathManager = ProxyPathManager(mockk<Proxy>(relaxed = true), isTestMode = true)

  // A manager with each of [keys] registered by an agent of its own, which it returns beside the agents.
  private fun managerWith(vararg keys: String): Pair<ProxyPathManager, Map<String, AgentContext>> {
    val manager = manager()
    val agents = keys.associateWith { AgentContext("remote-$it") }
    agents.forEach { (key, agent) -> manager.addPath(key, "", agent).shouldBeNull() }
    return manager to agents
  }

  init {
    "a path registered as given should be found under its key, with what the path map holds for it" {
      val (manager, agents) = managerWith("orders_metrics")

      val found = manager.registeredPath("orders_metrics").shouldNotBeNull()

      found.key shouldBe "orders_metrics"
      found.info.agentContexts.single() shouldBeSameInstanceAs agents.getValue("orders_metrics")
      found.info shouldBeSameInstanceAs manager.getAgentContextInfo("orders_metrics")
    }

    // Prometheus percent-encodes a path's every non-ASCII character, '%', and such characters as '!' and '*'.
    "a path Prometheus percent-encodes should be found decoded once, under the key it registered" {
      val spellings = mapOf("m%C3%A9triques" to "métriques", "a%21b%2Ac" to "a!b*c", "app%5Fmetrics" to "app_metrics")
      val (manager, agents) = managerWith(*spellings.values.toTypedArray())

      spellings.forEach { (sent, key) ->
        withClue(sent) {
          val found = manager.registeredPath(sent).shouldNotBeNull()
          found.key shouldBe key
          found.info.agentContexts.single() shouldBeSameInstanceAs agents.getValue(key)
        }
      }
    }

    "a key the path is as given should win over the key it decodes to" {
      val (manager, agents) = managerWith("m%C3%A9triques", "métriques")

      val found = manager.registeredPath("m%C3%A9triques").shouldNotBeNull()

      found.key shouldBe "m%C3%A9triques"
      found.info.agentContexts.single() shouldBeSameInstanceAs agents.getValue("m%C3%A9triques")
      manager.registeredPath("métriques").shouldNotBeNull().key shouldBe "métriques"
    }

    // Service discovery advertises m%C3%A9triques as registered, so Prometheus asks for it encoded again; one decoding
    // gives back that key, and never the one a second decoding would.
    "a double-encoded path should be decoded only once" {
      val (decodedOnly, _) = managerWith("métriques")
      decodedOnly.registeredPath("m%25C3%25A9triques").shouldBeNull()

      val (encodedToo, _) = managerWith("métriques", "m%C3%A9triques")
      encodedToo.registeredPath("m%25C3%25A9triques").shouldNotBeNull().key shouldBe "m%C3%A9triques"
    }

    // Registration takes a '%' that starts no escape, so such a key is still found as given.
    "a path that doesn't decode should name only a key it is as given" {
      val (manager, _) = managerWith("metrics", "cpu%")

      assertSoftly {
        manager.registeredPath("metrics%zz").shouldBeNull()
        manager.registeredPath("metrics%").shouldBeNull()
        manager.registeredPath("cpu%").shouldNotBeNull().key shouldBe "cpu%"
      }
    }

    // Registration refuses a blank path and a slash, encoded or not, and the resolver drops no slash of its own, as
    // getAgentContextInfo does, so neither a slash left as given nor one a decoding gives reaches a key.
    "'/', the empty path, and a path with a slash, as given or decoded, should name no key" {
      val (manager, _) = managerWith("metrics")

      assertSoftly {
        ["/", "", "/metrics", "//metrics", "%2Fmetrics", "%2fmetrics", "a%2fmetrics"].forEach { path ->
          withClue(path) { manager.registeredPath(path).shouldBeNull() }
        }
        manager.getAgentContextInfo("/metrics").shouldNotBeNull()
      }
    }

    // Scrape now's path is a query parameter Ktor has decoded once already.
    "a path already decoded should be looked up as given alone" {
      val (manager, _) = managerWith("métriques")

      manager.registeredPath("m%C3%A9triques", decodeOnce = false).shouldBeNull()
      manager.registeredPath("métriques", decodeOnce = false).shouldNotBeNull().key shouldBe "métriques"
    }

    "the resolver should look a path up as given first, and decoded only when that finds no key" {
      val info = AgentContextInfo(isConsolidated = false, agentContexts = [AgentContext("remote")])
      val lookup = mockk<(String) -> AgentContextInfo?>()
      every { lookup(any()) } returns null
      every { lookup("métriques") } returns info

      RegisteredPath.resolve("m%C3%A9triques", decodeOnce = true, lookup) shouldBe RegisteredPath("métriques", info)
      verifyOrder {
        lookup("m%C3%A9triques")
        lookup("métriques")
      }

      // Found as given, or with no escape to decode, or not to be decoded: one lookup.
      RegisteredPath.resolve("métriques", decodeOnce = true, lookup) shouldBe RegisteredPath("métriques", info)
      RegisteredPath.resolve("metrics", decodeOnce = true, lookup).shouldBeNull()
      RegisteredPath.resolve("a%21b", decodeOnce = false, lookup).shouldBeNull()
      verify(exactly = 1) { lookup("metrics") }
      verify(exactly = 1) { lookup("a%21b") }
      verify(exactly = 0) { lookup("a!b") }
      verify(exactly = 2) { lookup("métriques") }
    }

    "decodedOnce should decode a path once, and give null for one with no escape or a malformed one" {
      assertSoftly {
        RegisteredPath.decodedOnce("m%C3%A9triques") shouldBe "métriques"
        RegisteredPath.decodedOnce("m%25C3%25A9triques") shouldBe "m%C3%A9triques"
        RegisteredPath.decodedOnce("a%21b+c") shouldBe "a!b+c"
        RegisteredPath.decodedOnce("%2Fmetrics") shouldBe "/metrics"
        RegisteredPath.decodedOnce("metrics").shouldBeNull()
        RegisteredPath.decodedOnce("metrics%zz").shouldBeNull()
        RegisteredPath.decodedOnce("metrics%").shouldBeNull()
      }
    }
  }
}
