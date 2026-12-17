@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import com.pambrose.common.util.zip
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.prometheus.common.ScrapeResults
import java.io.IOException

// ScrapeBodies holds what one scrape's bodies hold once decoded against the in-flight result budgets, and to
// maxUnzippedContentSizeMBytes for all the path's agents together, until the scrape has been answered (December 16
// review, #3).
class ScrapeBodiesTest : StringSpec() {
  // A request for a path registered under [identity].
  private fun requestOf(identity: String = TEAM_A) =
    ScrapeRequestWrapper(
      agentContext = AgentContext("remote"),
      pathVal = "metrics",
      encodedQueryParamsVal = "",
      authHeaderVal = "",
      acceptVal = null,
      debugEnabledVal = false,
      identity = identity,
    )

  // [request]'s result, with [body] gzipped.
  private fun zipped(
    request: ScrapeRequestWrapper,
    body: String,
  ) = ScrapeResults(
    srAgentId = request.agentContext.agentId,
    srScrapeId = request.scrapeId,
    srValidResponse = true,
    srStatusCode = 200,
    srZipped = true,
    srContentAsZipped = body.zip(),
  )

  // [request]'s result, with [body] plain.
  private fun plain(
    request: ScrapeRequestWrapper,
    body: String,
  ) = ScrapeResults(
    srAgentId = request.agentContext.agentId,
    srScrapeId = request.scrapeId,
    srValidResponse = true,
    srStatusCode = 200,
    srContentAsText = body,
  )

  init {
    // The review's case: a body of one character repeated, which gzips to a few KiB and unzips to 10 MiB. Its result
    // was charged at its gzipped size, and that only until its agent's part of the scrape ended.
    "a decoded body should stay charged to its path's identity until the scrape is answered" {
      val budget = ResultBytes(Long.MAX_VALUE, Long.MAX_VALUE)
      val request = requestOf()
      val body = "a".repeat(10 shl 20)

      val bodies = ScrapeBodies(budget, maxBytes = 16L shl 20)
      val decoded = bodies.decode(request, zipped(request, body))
      val held = budget.heldBy(TEAM_A)
      bodies.close()

      decoded.text shouldBe body
      held shouldBe (10L shl 20)
      budget.held shouldBe 0L
    }

    // A plain body is the result's own text, which the result's charge already counts, so the charge moves to the body
    // rather than counting it twice, which refused a body of more than half the budget.
    "a plain body should move its result's charge to the body, counting it once" {
      val budget = ResultBytes(maxTotal = 1000, maxPerIdentity = 1000)
      val request = requestOf()
      val body = "a".repeat(600)
      request.chargeResult(600, budget) shouldBe null

      ScrapeBodies(budget, maxBytes = 1000).use { bodies ->
        bodies.decode(request, plain(request, body)).text shouldBe body
        budget.held shouldBe 600L
      }
      budget.held shouldBe 0L
    }

    "a body the in-flight result budgets refuse should hold nothing and say why" {
      val budget = ResultBytes(maxTotal = 100_000, maxPerIdentity = 100_000)
      val request = requestOf()

      val refused =
        ScrapeBodies(budget, maxBytes = 1L shl 20).use { bodies ->
          runCatching { bodies.decode(request, zipped(request, "a".repeat(200_000))) }.exceptionOrNull()
        }

      refused.shouldBeInstanceOf<ScrapeBodies.RefusedException>().message.orEmpty() shouldContain
        "maxInFlightResultMBytes"
      budget.held shouldBe 0L
    }

    // A consolidated path's agents' bodies are held to maxUnzippedContentSizeMBytes together, not each, so a scrape of
    // a path of many agents can't hold that much for each of them.
    "the bodies of a scrape should be held to maxBytes together" {
      val budget = ResultBytes(Long.MAX_VALUE, Long.MAX_VALUE)
      val first = requestOf()
      val second = requestOf()

      ScrapeBodies(budget, maxBytes = 100_000).use { bodies ->
        bodies.decode(first, zipped(first, "a".repeat(60_000))).byteCount shouldBe 60_000L
        val tooLarge = runCatching { bodies.decode(second, zipped(second, "b".repeat(60_000))) }.exceptionOrNull()

        tooLarge.shouldBeInstanceOf<ProxyUtils.ContentTooLargeException>().message.orEmpty() shouldContain
          "together exceeds limit of 100000 bytes"
        budget.held shouldBe 60_000L
      }
    }

    "a corrupt gzipped body should give back what it took" {
      val budget = ResultBytes(Long.MAX_VALUE, Long.MAX_VALUE)
      val request = requestOf()
      val whole = (0 until 200_000).joinToString("") { (it % 97).toString() }.zip()
      val cut =
        ScrapeResults(
          srAgentId = request.agentContext.agentId,
          srScrapeId = request.scrapeId,
          srValidResponse = true,
          srStatusCode = 200,
          srZipped = true,
          srContentAsZipped = whole.copyOf(whole.size / 2),
        )

      ScrapeBodies(budget, maxBytes = 16L shl 20).use { bodies ->
        runCatching { bodies.decode(request, cut) }.exceptionOrNull().shouldBeInstanceOf<IOException>()
        budget.held shouldBe 0L
      }
    }

    // A leg can still be decoding as the scrape ends, its client gone: what it takes after the close isn't charged,
    // since nothing would give it back.
    "close should give everything back once, and charge nothing after" {
      val budget = ResultBytes(Long.MAX_VALUE, Long.MAX_VALUE)
      val request = requestOf()
      val bodies = ScrapeBodies(budget, maxBytes = 1L shl 20)
      bodies.decode(request, zipped(request, "a".repeat(1000)))

      bodies.close()
      bodies.close()
      val late = bodies.decode(request, zipped(request, "b".repeat(1000)))

      late.byteCount shouldBe 1000L
      budget.held shouldBe 0L
    }
  }

  companion object {
    private const val TEAM_A = "team_a"
  }
}
