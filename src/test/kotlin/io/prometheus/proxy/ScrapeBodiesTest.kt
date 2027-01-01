@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import com.pambrose.common.util.zip
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.spyk
import io.prometheus.common.ScrapeResults
import io.prometheus.proxy.ProxyUtils.DecodedContent
import io.prometheus.proxy.relay.RelayFootprint
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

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
  ) = zipped(request, body.zip())

  // [request]'s result, with [bytes] as its gzipped body.
  private fun zipped(
    request: ScrapeRequestWrapper,
    bytes: ByteArray,
  ) = ScrapeResults(
    srAgentId = request.agentContext.agentId,
    srScrapeId = request.scrapeId,
    srValidResponse = true,
    srStatusCode = 200,
    srZipped = true,
    srContentAsZipped = bytes,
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

  // Decodes a gzipped body of [size] characters, as a scrape's agent would have sent it.
  private suspend fun ScrapeBodies.decodeZipped(size: Int): DecodedContent =
    requestOf().let { decode(it, zipped(it, "a".repeat(size)), binary = false) }

  // A budget that runs [action] once, as the second part of the first body is charged to it, and so with that body
  // partly decoded.
  private fun budgetThatPartway(action: () -> Unit): ResultBytes {
    val charges = AtomicInteger()
    return spyk(ResultBytes(Long.MAX_VALUE, Long.MAX_VALUE)).also { budget ->
      every { budget.tryAdd(any(), any(), any()) } answers {
        if (charges.incrementAndGet() == 2) action()
        callOriginal()
      }
    }
  }

  init {
    // The review's case: a body of one character repeated, which gzips to a few KiB and unzips to 10 MiB. Its result
    // was charged at its gzipped size, and that only until its agent's part of the scrape ended.
    "a decoded body should stay charged to its path's identity until the scrape is answered" {
      val budget = ResultBytes(Long.MAX_VALUE, Long.MAX_VALUE)
      val request = requestOf()
      val body = "a".repeat(10 shl 20)

      val bodies = ScrapeBodies(budget, maxBytes = 16L shl 20)
      val decoded = bodies.decode(request, zipped(request, body), binary = false)
      val held = budget.heldBy(TEAM_A)
      bodies.close()

      decoded.text shouldBe body
      held shouldBe RelayFootprint.text(body)
      budget.held shouldBe 0L
    }

    // A string with a character past Latin-1 holds two bytes for each of its characters, about twice the UTF-8 bytes of
    // a body that is ASCII but for one, so a body charged by its bytes held twice what it was charged. It's charged for
    // what its text holds, as a plain result is, and still held to maxBytes by its bytes.
    "a decoded body past Latin-1 should be charged for what its text holds, and held to maxBytes by its bytes" {
      val budget = ResultBytes(Long.MAX_VALUE, Long.MAX_VALUE)
      val request = requestOf()
      val body = "a".repeat(100_000) + "\u20ac"

      ScrapeBodies(budget, maxBytes = 150_000).use { bodies ->
        bodies.decode(request, zipped(request, body), binary = false).byteCount shouldBe 100_003L
        budget.heldBy(TEAM_A) shouldBe RelayFootprint.text(body)
      }
      RelayFootprint.text(body) shouldBe RelayFootprint.STRING + 2 * 100_001L
      budget.held shouldBe 0L
    }

    // A plain body is the result's own text, which the result's charge already counts, so the charge moves to the body
    // rather than counting it twice, which refused a body of more than half the budget.
    "a plain body should move its result's charge to the body, counting it once" {
      val budget = ResultBytes(maxTotal = 1000, maxPerIdentity = 1000)
      val request = requestOf()
      val body = "a".repeat(600)
      request.chargeResult(RelayFootprint.text(body), budget) shouldBe null

      ScrapeBodies(budget, maxBytes = 1000).use { bodies ->
        bodies.decode(request, plain(request, body), binary = false).text shouldBe body
        budget.held shouldBe RelayFootprint.text(body)
      }
      budget.held shouldBe 0L
    }

    // The move gave the result's charge back, and then took the body's: another scrape could take what the release
    // freed in between, and the body, already admitted, failed with a 503. The spy plays that scrape, taking whatever a
    // release frees.
    "a plain body's charge should move to it in one change, so no other scrape can take a part of it in between" {
      val body = "a".repeat(600)
      val footprint = RelayFootprint.text(body)
      val budget = spyk(ResultBytes(maxTotal = footprint, maxPerIdentity = footprint))
      val request = requestOf()
      request.chargeResult(footprint, budget) shouldBe null
      every { budget.release(TEAM_A, any()) } answers {
        callOriginal()
        budget.tryAdd(TEAM_B, secondArg()) { "another scrape" }
      }

      ScrapeBodies(budget, maxBytes = 1000).use { bodies ->
        bodies.decode(request, plain(request, body), binary = false).text shouldBe body
        budget.heldBy(TEAM_A) shouldBe footprint
      }
    }

    // The move marked the result given back while its scrape was still tracked, so a chunk a hostile agent sent for the
    // scrape after it was kept uncharged, up to maxZippedContentSizeMBytes, until the scrape ended. The result goes on
    // being charged for what comes after, which the scrape's end gives back.
    "a chunk that comes after a plain body's charge has moved should be charged, and given back as the scrape ends" {
      val budget = ResultBytes(Long.MAX_VALUE, Long.MAX_VALUE)
      val request = requestOf()
      val body = "a".repeat(600)
      request.chargeResult(RelayFootprint.text(body), budget) shouldBe null

      ScrapeBodies(budget, maxBytes = 1000).use { bodies ->
        bodies.decode(request, plain(request, body), binary = false)
        request.chargeChunk(100, budget) shouldBe null
        budget.held shouldBe RelayFootprint.text(body) + 100
        request.releaseResult(budget)
        budget.held shouldBe RelayFootprint.text(body)
      }
      budget.held shouldBe 0L
    }

    "a body the in-flight result budgets refuse should hold nothing and say why" {
      val budget = ResultBytes(maxTotal = 100_000, maxPerIdentity = 100_000)
      val request = requestOf()

      val refused =
        ScrapeBodies(budget, maxBytes = 1L shl 20).use { bodies ->
          runCatching { bodies.decode(request, zipped(request, "a".repeat(200_000)), binary = false) }.exceptionOrNull()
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
        bodies.decode(first, zipped(first, "a".repeat(60_000)), binary = false).byteCount shouldBe 60_000L
        val tooLarge =
          runCatching { bodies.decode(second, zipped(second, "b".repeat(60_000)), binary = false) }.exceptionOrNull()

        tooLarge.shouldBeInstanceOf<ProxyUtils.ContentTooLargeException>().message.orEmpty() shouldContain
          "together exceeds limit of 100000 bytes"
        budget.held shouldBe RelayFootprint.text("a".repeat(60_000))
      }
    }

    // The bodies were decoded at the same time, so one that was refused once it had grown past what was left took room
    // from the others until then: a body that fits was refused too, and on some scrapes none was kept.
    "a body that's refused should cost one that fits nothing, though both come at once" {
      coroutineScope {
        lateinit var bodies: ScrapeBodies
        lateinit var second: Deferred<Result<DecodedContent>>
        // The second body comes when a part of the first has been charged, and the first is past the limit by itself.
        val budget =
          budgetThatPartway {
            second = async(start = CoroutineStart.UNDISPATCHED) { runCatching { bodies.decodeZipped(140_000) } }
          }
        bodies = ScrapeBodies(budget, maxBytes = 200_000)

        runCatching { bodies.decodeZipped(250_000) }.exceptionOrNull()
          .shouldBeInstanceOf<ProxyUtils.ContentTooLargeException>()
        second.await().getOrThrow().byteCount shouldBe 140_000L
        bodies.close()
        budget.held shouldBe 0L
      }
    }

    // The bodies take turns, so one whose scrape ends as it waits must leave its turn to the next.
    "a body cancelled as it waits for its turn should hold up no other" {
      coroutineScope {
        lateinit var bodies: ScrapeBodies
        lateinit var waiting: Job
        val budget =
          budgetThatPartway {
            waiting = launch(start = CoroutineStart.UNDISPATCHED) { bodies.decodeZipped(1_000) }
            waiting.cancel()
          }
        bodies = ScrapeBodies(budget, maxBytes = 1L shl 20)

        bodies.decodeZipped(150_000).byteCount shouldBe 150_000L
        waiting.join()
        withTimeout(10.seconds) { bodies.decodeZipped(1_000) }.byteCount shouldBe 1_000L
        bodies.close()
        budget.held shouldBe 0L
      }
    }

    "a corrupt gzipped body should give back what it took" {
      val budget = ResultBytes(Long.MAX_VALUE, Long.MAX_VALUE)
      val request = requestOf()
      val whole = (0 until 200_000).joinToString("") { (it % 97).toString() }.zip()
      val cut = zipped(request, whole.copyOf(whole.size / 2))

      ScrapeBodies(budget, maxBytes = 16L shl 20).use { bodies ->
        runCatching { bodies.decode(request, cut, binary = false) }.exceptionOrNull().shouldBeInstanceOf<IOException>()
        budget.held shouldBe 0L
      }
    }

    // A protobuf body is held as its bytes, one a byte, and is limited, charged, and given back as a text one is.
    "a binary body should be decoded to its own bytes, charged for them, and given back" {
      val budget = ResultBytes(Long.MAX_VALUE, Long.MAX_VALUE)
      val request = requestOf()
      val body = ByteArray(256) { it.toByte() }

      ScrapeBodies(budget, maxBytes = 256).use { bodies ->
        val decoded = bodies.decode(request, zipped(request, body.zip()), binary = true)

        decoded.binary?.bytes?.toList() shouldBe body.toList()
        decoded.text shouldBe ""
        decoded.byteCount shouldBe 256L
        budget.heldBy(TEAM_A) shouldBe 256L
      }
      budget.held shouldBe 0L
    }

    "a binary body past maxBytes, or past the budgets, should be refused, and hold nothing" {
      val request = requestOf()
      val result = zipped(request, ByteArray(257) { it.toByte() }.zip())
      val unlimited = ResultBytes(Long.MAX_VALUE, Long.MAX_VALUE)
      val full = ResultBytes(maxTotal = 256, maxPerIdentity = 256)

      val tooLarge = runCatching { ScrapeBodies(unlimited, maxBytes = 256).decode(request, result, binary = true) }
      val refused = runCatching { ScrapeBodies(full, maxBytes = 1000).decode(request, result, binary = true) }

      tooLarge.exceptionOrNull().shouldBeInstanceOf<ProxyUtils.ContentTooLargeException>()
      refused.exceptionOrNull().shouldBeInstanceOf<ScrapeBodies.RefusedException>()
      unlimited.held shouldBe 0L
      full.held shouldBe 0L
    }

    // A leg can still be decoding as the scrape ends, its client gone: what it takes after the close isn't charged,
    // since nothing would give it back.
    "close should give everything back once, and charge nothing after" {
      val budget = ResultBytes(Long.MAX_VALUE, Long.MAX_VALUE)
      val request = requestOf()
      val bodies = ScrapeBodies(budget, maxBytes = 1L shl 20)
      bodies.decode(request, zipped(request, "a".repeat(1000)), binary = false)

      bodies.close()
      bodies.close()
      val late = bodies.decode(request, zipped(request, "b".repeat(1000)), binary = false)

      late.byteCount shouldBe 1000L
      budget.held shouldBe 0L
    }
  }

  companion object {
    private const val TEAM_A = "team_a"
    private const val TEAM_B = "team_b"
  }
}
