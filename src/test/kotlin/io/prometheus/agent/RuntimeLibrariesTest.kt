@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.prometheus.Agent
import io.prometheus.agent.RuntimeLibraries.Library
import io.prometheus.agent.RuntimeLibraries.isAtLeast

// An embedded agent refuses to start on a library its app's dependency management sets below the version it runs on,
// as Spring Boot 4.0 and 4.1 set kotlinx-coroutines and the Prometheus client, naming the property that sets it.
class RuntimeLibrariesTest : StringSpec() {
  // The checked libraries, with [coroutines] and [prometheus] as the versions found
  private fun libraries(
    coroutines: String?,
    prometheus: String?,
  ) = RuntimeLibraries.installed().let { (c, p) ->
    [
      Library(c.name, c.minimum, c.springBootProperty, c.springBootReleases, coroutines),
      Library(p.name, p.minimum, p.springBootProperty, p.springBootReleases, prometheus),
    ]
  }

  init {
    "the versions this JVM has are read, and are ones the agent runs on" {
      val (coroutines, prometheus) = RuntimeLibraries.installed()

      coroutines.version.shouldNotBeNull()
      prometheus.version.shouldNotBeNull()
      RuntimeLibraries.requireSupported()
    }

    "Spring Boot 4.2's versions pass" {
      RuntimeLibraries.requireSupported(libraries(coroutines = "1.11.0", prometheus = "1.10.0"))
    }

    "Spring Boot 4.1.1's kotlinx-coroutines is refused, naming kotlin-coroutines.version" {
      val refused =
        shouldThrow<IllegalStateException> {
          RuntimeLibraries.requireSupported(libraries(coroutines = "1.10.2", prometheus = "1.7.0"))
        }

      refused.message shouldBe
        "The agent needs kotlinx-coroutines 1.11.0 or later, and finds 1.10.2, which the app's dependency " +
        "management sets, as Spring Boot 4.0 and 4.1 do: with Spring Boot, set its kotlin-coroutines.version " +
        "property to 1.11.0 or later."
    }

    "Spring Boot 4.0's versions are both refused, in one message naming both properties" {
      val refused =
        shouldThrow<IllegalStateException> {
          RuntimeLibraries.requireSupported(libraries(coroutines = "1.10.2", prometheus = "1.4.3"))
        }

      refused.message shouldBe
        "The agent needs kotlinx-coroutines 1.11.0 or later, and finds 1.10.2, which the app's dependency " +
        "management sets, as Spring Boot 4.0 and 4.1 do: with Spring Boot, set its kotlin-coroutines.version " +
        "property to 1.11.0 or later. The agent needs the Prometheus Java client 1.7.0 or later, and finds 1.4.3, " +
        "which the app's dependency management sets, as Spring Boot 4.0 and 4.1.0 do: with Spring Boot, set its " +
        "prometheus-client.version property to 1.7.0 or later."
    }

    "Spring Boot 4.1.0's Prometheus client is refused" {
      libraries(coroutines = "1.11.0", prometheus = "1.5.1").mapNotNull { it.problem() } shouldHaveSize 1
    }

    "a version that can't be read passes" {
      RuntimeLibraries.requireSupported(libraries(coroutines = null, prometheus = null))
      libraries(coroutines = null, prometheus = "1.4.3").first().problem().shouldBeNull()
    }

    "a version compares by its leading dotted numbers" {
      isAtLeast("1.11.0", "1.11.0").shouldBeTrue()
      isAtLeast("1.11.1", "1.11.0").shouldBeTrue()
      isAtLeast("1.12", "1.11.0").shouldBeTrue()
      isAtLeast("2.0.0", "1.11.0").shouldBeTrue()
      isAtLeast("1.11.0-RC2", "1.11.0").shouldBeTrue()
      isAtLeast("1.11", "1.11.0").shouldBeTrue()

      isAtLeast("1.10.2", "1.11.0").shouldBeFalse()
      isAtLeast("1.9.99", "1.11.0").shouldBeFalse()
      isAtLeast("1.10.2-RC", "1.11.0").shouldBeFalse()
      isAtLeast("0.11.0", "1.11.0").shouldBeFalse()
    }

    // The cases above call requireSupported themselves, so an embedded start that skipped it passed them all, and an
    // app on Spring Boot 4.0 or 4.1 started an agent that failed once it ran, and never served. Each way to start one
    // refuses, before it builds the agent; startIfConfigured logs the refusal and tells its onFailure handlers.
    "an embedded start should refuse an app's kotlinx-coroutines below the agent's, however it starts the agent" {
      val tooOld = libraries(coroutines = "1.10.2", prometheus = RuntimeLibraries.MIN_PROMETHEUS_CLIENT)
      val heard = mutableListOf<Exception>()
      val config =
        embeddedAgent {
          proxy = "localhost:1"
          onFailure { _, e -> heard += e }
        }

      // What [start] threw, an agent it started anyway stopped
      fun thrownBy(start: () -> EmbeddedAgentInfo): Throwable? = runCatching { start().shutdown() }.exceptionOrNull()

      mockkObject(RuntimeLibraries)
      try {
        every { RuntimeLibraries.installed() } returns tooOld

        val refusals =
          [
            thrownBy { config.start(logBanner = false) },
            thrownBy { Agent.startAsyncAgent(config.toConfig(), logBanner = false) },
          ]
        val kept = config.startIfConfigured(logBanner = false) { _, e -> heard += e }
        kept?.shutdown()
        kept.shouldBeNull()

        (refusals + heard).forEach { refusal ->
          refusal.shouldBeInstanceOf<IllegalStateException>().message shouldContain "kotlin-coroutines.version"
        }
        // The builder's handler, then the call's
        heard.size shouldBe 2
      } finally {
        unmockkObject(RuntimeLibraries)
      }
    }

    "a version with no leading number can't be compared, and passes" {
      isAtLeast("unknown", "1.11.0").shouldBeTrue()
      isAtLeast("", "1.11.0").shouldBeTrue()
    }
  }
}
