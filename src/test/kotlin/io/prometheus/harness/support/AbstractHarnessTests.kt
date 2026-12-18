package io.prometheus.harness.support

import com.pambrose.common.util.simpleClassName
import io.kotest.core.spec.style.StringSpec
import io.prometheus.harness.HarnessConstants.HARNESS_CONFIG
import kotlin.time.Duration.Companion.seconds

abstract class AbstractHarnessTests(
  private val argsProvider: () -> ProxyCallTestArgs,
) : StringSpec() {
  init {
    // proxyCallTest runs a sequential and a parallel scrape phase, each guarded by
    // withTimeout(HARNESS_CONFIG.proxyCallTimeoutSecs). Kotest's test and invocation timeouts
    // default to 10 minutes, under the sum of both phases at XXLARGE (2 x 480s). Raise the
    // spec-level ceilings above that sum so the code's withTimeout stays the real limit (and
    // failures surface with its message, not a Kotest cutoff).
    val harnessTimeoutMillis = ((HARNESS_CONFIG.proxyCallTimeoutSecs * 2) + 60).seconds.inWholeMilliseconds
    timeout = harnessTimeoutMillis
    invocationTimeout = harnessTimeoutMillis

    "should scrape metrics through proxy" {
      HarnessTests.proxyCallTest(argsProvider())
    }

    "should chunk a scrape larger than the chunk size and deliver it intact" {
      HarnessTests.chunkedScrapeTest(
        argsProvider().agent,
        argsProvider().proxyPort,
        simpleClassName,
      )
    }

    "should answer scrapes in flight at once, each with its own target's body" {
      HarnessTests.concurrentScrapeTest(
        argsProvider().agent,
        argsProvider().proxyPort,
        simpleClassName,
      )
    }

    "should return not found for missing path" {
      BasicHarnessTests.missingPathTest(
        argsProvider().proxyPort,
        simpleClassName,
      )
    }

    "should return not found for invalid path" {
      BasicHarnessTests.invalidPathTest(
        argsProvider().proxyPort,
        simpleClassName,
      )
    }

    "should add and remove paths correctly" {
      BasicHarnessTests.addRemovePathsTest(
        argsProvider().agent.pathManager,
        argsProvider().proxyPort,
        simpleClassName,
      )
    }

    "should add and remove paths correctly under concurrent access" {
      BasicHarnessTests.threadedAddRemovePathsTest(
        argsProvider().agent.pathManager,
        argsProvider().proxyPort,
        simpleClassName,
      )
    }

    "should handle invalid agent URL gracefully" {
      BasicHarnessTests.invalidAgentUrlTest(
        argsProvider().agent.pathManager,
        argsProvider().proxyPort,
        simpleClassName,
      )
    }

    "should timeout when scrape exceeds deadline" {
      HarnessTests.timeoutTest(
        argsProvider().agent.pathManager,
        simpleClassName,
        argsProvider().proxyPort,
      )
    }
  }
}
