@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import ch.qos.logback.classic.Level
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.prometheus.Agent
import io.prometheus.common.Exposition
import io.prometheus.common.ScrapeResults
import io.prometheus.common.captureLogs
import io.prometheus.common.dashboard.gunzip
import io.prometheus.common.protobufNames
import io.prometheus.common.testConfigVals
import io.prometheus.grpc.ScrapeRequest
import io.prometheus.grpc.registerPathResponse
import io.prometheus.grpc.scrapeRequest
import io.prometheus.metrics.core.metrics.Gauge
import io.prometheus.metrics.core.metrics.Histogram
import io.prometheus.metrics.model.registry.PrometheusRegistry
import website.EmbeddedAgentSourceJavaExample
import website.runWorker
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A path an embedded host serves from code, through a [MetricsSource], rather than from a URL: [AgentHttpService] asks
 * the source in-process, in a text format the scrape accepts, and treats what it writes as it treats a target's body,
 * with the path's filter, the size limit, and the scrape timeout. The builder's `source()` is covered in
 * `EmbeddedAgentConfigTest`, and a scrape through a proxy in `EmbeddedAgentApiTest`.
 */
class MetricsSourceTest : StringSpec() {
  // A mock agent with a real path manager, whose filter on /metrics drops [denied], a regular expression.
  private fun agent(
    maxContentLengthMBytes: Int = 10,
    scrapeTimeoutSecs: Int = 10,
    denied: String = "denied_metric",
    filterSettings: String = "",
  ): Agent {
    val options = mockk<AgentOptions>(relaxed = true)
    every { options.maxCacheSize } returns 100
    every { options.maxCacheAgeMins } returns 30
    every { options.maxCacheIdleMins } returns 10
    every { options.cacheCleanupIntervalMins } returns 5
    every { options.scrapeTimeoutSecs } returns scrapeTimeoutSecs
    every { options.minGzipSizeBytes } returns 1_000_000
    every { options.maxContentLengthMBytes } returns maxContentLengthMBytes
    every { options.chunkContentSizeBytes } returns 32 * 1024
    every { options.metricsSources } returns []
    val grpc = mockk<AgentGrpcService>(relaxed = true)
    coEvery { grpc.registerPathOnProxy(any(), any(), any(), any()) } returns registerPathResponse {
      valid = true
      pathId = 1L
    }
    return mockk<Agent>(relaxed = true).also { agent ->
      every { agent.options } returns options
      every { agent.configVals } returns testConfigVals(
        """
        agent {
          pathConfigs = []
          filters = [{ path = "metrics", metricNameAllow = [], metricNameDeny = ["$denied"] $filterSettings }]
        }
        proxy { auth = [] }
        """,
      )
      every { agent.collectsMetrics } returns false
      every { agent.isTestMode } returns true
      every { agent.grpcService } returns grpc
      every { agent.scrapeHistory } returns null
      val pathManager = AgentPathManager(agent)
      every { agent.pathManager } returns pathManager
    }
  }

  private fun request(
    accept: String = "",
    params: String = "",
    path: String = "metrics",
    timeout: Duration = Duration.ZERO,
    protobuf: Boolean = false,
  ) = scrapeRequest {
    agentId = "agent-1"
    scrapeId = 1L
    this.path = path
    this.accept = accept
    encodedQueryParams = params
    debugEnabled = true
    scrapeTimeoutMillis = timeout.inWholeMilliseconds
    this.protobuf = protobuf
  }

  // A source stuck in a call that ignores interrupts, as a socket read does, until [release] counts down, which a
  // daemon thread does after 15 seconds in any case, so a regression fails its test rather than hanging it. [calls]
  // counts its calls.
  private fun stuckSource(
    release: CountDownLatch,
    calls: AtomicInteger = AtomicInteger(),
  ): MetricsSource {
    thread(isDaemon = true) {
      Thread.sleep(15_000)
      release.countDown()
    }
    return MetricsSource { _, _, out ->
      calls.incrementAndGet()
      while (release.count > 0) {
        try {
          release.await()
        } catch (_: InterruptedException) {
          // Ignored, as a socket read ignores it
        }
      }
      out.write(BODY.toByteArray())
      TEXT_FORMAT
    }
  }

  // A scrape of [request]'s path, served by [source], as the proxy asks for it.
  private suspend fun scraped(
    agent: Agent = agent(),
    request: ScrapeRequest = request(),
    source: MetricsSource,
  ): ScrapeResults {
    agent.pathManager.registerPath(request.path, IN_PROCESS_TARGET, metricsSource = source)
    val service = AgentHttpService(agent)
    return try {
      service.fetchScrapeUrl(request)
    } finally {
      service.close()
    }
  }

  // The Accept header the source of [path] is asked with for a scrape that sent [accept], through a proxy that can
  // carry protobuf.
  private suspend fun sentTo(
    agent: Agent,
    path: String,
    accept: String,
  ): String {
    var sent = "?"
    scraped(agent, request(accept, path = path, protobuf = true)) { asked, _, _ ->
      sent = asked
      TEXT_FORMAT
    }
    return sent
  }

  // The names of the metric families in a scrape's body, in either form
  private fun ScrapeResults.familyNames(): List<String> =
    if (srZipped)
      protobufNames(gunzip(srContentAsZipped))
    else
      srContentAsText.lines().mapNotNull { Exposition.commentFamily(it) }.distinct().sorted()

  init {
    "a path served by a MetricsSource should be scraped in-process, in the content type the source wrote" {
      val results =
        scraped { _, _, out ->
          out.write(BODY.toByteArray())
          OPEN_METRICS
        }

      results.apply {
        srStatusCode shouldBe 200
        srValidResponse.shouldBeTrue()
        srContentType shouldBe OPEN_METRICS
        srContentAsText shouldContain "kept_metric 1"
        srUrl shouldBe IN_PROCESS_TARGET
        scrapeCounterMsg shouldBe "success"
      }
    }

    "a source that names no content type should be taken to have written the Prometheus text format" {
      scraped { _, _, out ->
        out.write(BODY.toByteArray())
        ""
      }.srContentType shouldBe TEXT_FORMAT
    }

    // Java's way of naming no content type, which Kotlin doesn't check a call's result for: it failed every scrape with
    // a NullPointerException from the stdlib, though the source wrote its metrics.
    "a source in Java that returns null for its content type should be taken to have written the text format" {
      scraped(source = NullContentTypeSource(BODY)).apply {
        srStatusCode shouldBe 200
        srValidResponse.shouldBeTrue()
        srContentType shouldBe TEXT_FORMAT
        srContentAsText shouldContain "kept_metric 1"
        scrapeCounterMsg shouldBe "success"
      }
    }

    // Prometheus asks for protobuf first when native histograms are on, which the agent asks for only when the proxy
    // can carry it, and asks an exporter for some families only with name[] parameters, as the Prometheus client
    // libraries read them.
    "the source should be asked for a text format the scrape accepts, and for the families named with name[]" {
      var accept = "?"
      var names: Set<String> = ["?"]
      scraped(
        request =
          request(
            accept = "$PROTOBUF;q=0.7,text/plain;version=0.0.4;q=0.3",
            params = "name%5B%5D=kept_metric&debug=1&name%5B%5D=jvm_info",
          ),
      ) { a, n, out ->
        accept = a
        names = n
        out.write(BODY.toByteArray())
        TEXT_FORMAT
      }.srStatusCode shouldBe 200

      accept shouldBe "text/plain;version=0.0.4;q=0.3"
      names shouldBe ["kept_metric", "jvm_info"]
    }

    // The registry's histogram is native and classic, as the Prometheus client makes one by default; the text formats
    // carry only its classic buckets, and the protobuf one both.
    "a registry source should be read in protobuf when Prometheus asks for it and the proxy can carry it" {
      val registry = PrometheusRegistry()
      Histogram.builder().name("order_seconds").help("Orders").register(registry).observe(0.3)
      val agent = agent()
      agent.pathManager.registerPath(OTHER_PATH, IN_PROCESS_TARGET, metricsSource = MetricsSource.of(registry))
      val service = AgentHttpService(agent)
      val accept = "$PROTOBUF;q=0.7,text/plain;q=0.3"
      try {
        val carried = service.fetchScrapeUrl(request(accept, path = OTHER_PATH, protobuf = true))
        val notCarried = service.fetchScrapeUrl(request(accept, path = OTHER_PATH))

        carried.srContentType shouldContain Exposition.PROTOBUF_MEDIA_TYPE
        carried.srZipped.shouldBeTrue()
        notCarried.srContentType shouldContain "text/plain"
        notCarried.srContentAsText shouldContain "order_seconds_bucket"
      } finally {
        service.close()
      }
    }

    // The second header hides protobuf in another type's parameter, where the Prometheus Java client would find it.
    "a filtered registry source should be read in protobuf, without the families its filter drops" {
      val registry = PrometheusRegistry()
      Histogram.builder().name("kept_seconds").register(registry).observe(0.3)
      Gauge.builder().name("denied_metric").register(registry).set(2.0)

      [
        "$PROTOBUF;q=0.7,text/plain;q=0.3" to Exposition.PROTOBUF_MEDIA_TYPE,
        "text/plain;a=$PROTOBUF" to "text/plain",
      ].forEach { (accept, mediaType) ->
        val results = scraped(request = request(accept, protobuf = true), source = MetricsSource.of(registry))

        results.srStatusCode shouldBe 200
        results.srContentType shouldContain mediaType
        results.familyNames() shouldBe ["kept_seconds"]
      }
    }

    // For dots, the Prometheus Java client doubles the underscores of even an ordinary name, so a denied family got
    // through as internal__secret__value. A dotted name keeps two spellings, which its rule covers.
    "a filtered registry source should give no denied family, however the scrape asks for names to be escaped" {
      val registry = PrometheusRegistry()
      ["kept_metric", "orders.open", "internal_secret_value", "billing.secret.value"].forEach { name ->
        Gauge.builder().name(name).register(registry).set(1.0)
      }
      val source = MetricsSource.of(registry)
      val agent = agent(denied = "(internal_|billing[._])secret.*")

      ["text/plain", "application/openmetrics-text;version=1.0.0", PROTOBUF].forEach { format ->
        [
          format to ["kept_metric", "orders_open"],
          "$format;escaping=allow-utf-8" to ["kept_metric", "orders.open"],
          "$format;escaping=underscores" to ["kept_metric", "orders_open"],
          // Asked with any of these as it is, the client writes names for dots or values escaping
          "$format;escaping=dots" to ["kept_metric", "orders_open"],
          "$format;escaping=values" to ["kept_metric", "orders_open"],
          "$format; escaping = dots ;q=0.5" to ["kept_metric", "orders_open"],
          "$format;escaping=dots=" to ["kept_metric", "orders_open"],
          "$format;escaping=dots;escaping=allow-utf-8" to ["kept_metric", "orders_open"],
          "$format,*/*;escaping=values;q=0.1" to ["kept_metric", "orders_open"],
          "$format;a=\"b,text/plain;escaping=dots;c=d\"" to ["kept_metric", "orders_open"],
          "$format;${Char(1)}escaping=dots" to ["kept_metric", "orders_open"],
        ].forEach { (accept, expected) ->
          withClue(accept) {
            val results = scraped(agent, request(accept, protobuf = true), source)

            results.srStatusCode shouldBe 200
            results.srContentType shouldContain format.substringBefore(';')
            results.familyNames() shouldBe expected
          }
        }
      }
    }

    // Targets read the header differently: in which case a parameter's name counts, whether a quoted value ends at a
    // comma or semicolon inside it, and which of two parameters wins. So what a filtered path's source is asked with is
    // written afresh from what the agent knows, and reads the same to all of them.
    "a filtered path's source should be asked for names only as they are or with underscores, and only in UTF-8" {
      val agent = agent()
      val prometheus =
        "$PROTOBUF;escaping=allow-utf-8;q=0.6,application/openmetrics-text;version=1.0.0;escaping=allow-utf-8;q=0.5," +
          "application/openmetrics-text;version=0.0.1;q=0.4,text/plain;version=1.0.0;escaping=allow-utf-8;q=0.3," +
          "text/plain;version=0.0.4;q=0.2,*/*;q=0.1"
      [
        prometheus to prometheus,
        prometheus.replace("allow-utf-8", "dots") to prometheus.replace("allow-utf-8", "underscores"),
        "text/plain;escaping=underscores" to "text/plain;escaping=underscores",
        "text/plain" to "text/plain",
        "" to "",
        "text/plain;escaping=values" to "text/plain;escaping=underscores",
        "text/plain;escaping=other" to "text/plain;escaping=underscores",
        "text/plain;escaping=" to "text/plain;escaping=underscores",
        "text/plain;escaping" to "text/plain;escaping=underscores",
        "text/plain;Escaping=Dots" to "text/plain;escaping=underscores",
        "text/plain ; escaping = dots ; q = 0.5" to "text/plain;escaping=underscores;q=0.5",
        "text/plain;escaping=\"dots\"" to "text/plain;escaping=underscores",
        "text/plain;escaping=\"allow-utf-8\"" to "text/plain;escaping=underscores",
        "text/plain;escaping=dots=" to "text/plain;escaping=underscores",
        "text/plain;escaping=dots;escaping=values" to "text/plain;escaping=underscores;escaping=underscores",
        "text/plain;escaping=allow-utf-8;escaping=dots" to "text/plain;escaping=allow-utf-8;escaping=underscores",
        "*/*;escaping=dots" to "*/*;escaping=underscores",
        "text/plain,application/json;escaping=dots" to "text/plain",
        "text/plain;version=\"1;escaping=dots\"" to "text/plain;escaping=underscores",
        "text/plain;a=\"b,text/plain;escaping=dots\"" to "text/plain,text/plain;escaping=underscores",
        "text/plain;a=\"b,c;escaping=dots\"" to "text/plain",
        "text/plain;a=escaping=dots;version=1.0.0" to "text/plain;version=1.0.0",
        "text/plain;${Char(1)}escaping=dots" to "text/plain",
        // The filter reads text only as UTF-8
        "text/plain;version=0.0.4;charset=utf-8;q=0.5" to "text/plain;version=0.0.4;charset=utf-8;q=0.5",
        "text/plain; Charset = UTF-8" to "text/plain;charset=utf-8",
        "text/plain;version=0.0.4;charset=utf-16" to "text/plain;version=0.0.4",
        "text/plain;charset=utf-8;charset=utf-16le" to "text/plain;charset=utf-8",
        "text/plain;charset=ibm037,*/*;charset=utf-32;q=0.1" to "text/plain,*/*;q=0.1",
        "text/plain;charset=\"utf-16\"" to "text/plain",
        "text/plain;charset=" to "text/plain",
      ].forEach { (accept, expected) ->
        withClue(accept) {
          sentTo(agent, "metrics", accept) shouldBe expected
          // A path with no filter is asked with the scrape's header as it is
          sentTo(agent, OTHER_PATH, accept) shouldBe accept
        }
      }
    }

    "a filter's allowedQueryParams should hold for the families a scrape names" {
      val query = "name%5B%5D=kept_metric"
      [
        "" to ["kept_metric"],
        ", allowedQueryParams = [\"name[]\"]" to ["kept_metric"],
        ", allowedQueryParams = []" to [],
      ].forEach { (filterSettings, expected) ->
        withClue(filterSettings) {
          var names: Set<String> = ["?"]
          scraped(agent(filterSettings = filterSettings), request(params = query)) { _, n, _ ->
            names = n
            TEXT_FORMAT
          }
          names shouldBe expected.toSet()
        }
      }
    }

    "a scrape that names no families should ask the source for all of them" {
      var names: Set<String> = ["?"]
      scraped { _, n, out ->
        names = n
        out.write(BODY.toByteArray())
        TEXT_FORMAT
      }
      names shouldBe []
    }

    "the path's metric filter should apply to what the source wrote" {
      val results =
        scraped { _, _, out ->
          out.write(BODY.toByteArray())
          TEXT_FORMAT
        }

      results.srContentAsText shouldContain "kept_metric"
      results.srContentAsText shouldNotContain "denied_metric"
      results.filteredSize shouldBeLessThan results.rawSize
    }

    "a source that throws should fail the scrape, saying why" {
      val results = scraped { _, _, _ -> throw IOException("registry closed") }

      results.apply {
        srStatusCode shouldBe 503
        srValidResponse.shouldBeFalse()
        srFailureReason shouldContain "registry closed"
        scrapeCounterMsg shouldBe "failure"
      }
    }

    // The agent made no HTTP request, so its log names the target, in-process, not how it was fetched.
    "a source that throws should be logged as its scrape's failure, not an HTTP request's" {
      val lines =
        captureLogs<ScrapeResults>(Level.WARN) {
          scraped { _, _, _ -> throw IOException("registry closed") }
        }.map { it.formattedMessage }

      lines.any { it.startsWith("Scrape of $IN_PROCESS_TARGET failed") && "registry closed" in it }.shouldBeTrue()
      lines.none { "HTTP request" in it }.shouldBeTrue()
    }

    // A source may write from several threads at once, as a registry's collectors can; each write is atomic, so every
    // byte arrives.
    "a source that writes from several threads at once should have every byte it wrote" {
      val results =
        scraped { _, _, out ->
          List(WRITERS) { writer -> thread { repeat(WRITES) { out.write('a'.code + writer) } } }.forEach { it.join() }
          ""
        }

      results.srStatusCode shouldBe 200
      results.rawSize shouldBe WRITERS * WRITES
    }

    // The limit is a memory bound, as it is on a target's body, so the source is stopped as it passes it.
    "a source that writes more than maxContentLengthMBytes should be stopped, and the scrape refused" {
      var written = 0L
      val results =
        scraped(agent(maxContentLengthMBytes = 1)) { _, _, out ->
          val chunk = ByteArray(64 * 1024) { 'a'.code.toByte() }
          repeat(100) {
            out.write(chunk)
            written += chunk.size
          }
          TEXT_FORMAT
        }

      results.srStatusCode shouldBe 413
      results.srFailureReason shouldContain "maximum"
      written shouldBeLessThan 2L * 1024 * 1024
    }

    "a source that outlasts the scrape timeout should be interrupted, and the scrape time out" {
      val interrupted = AtomicBoolean()
      val started = TimeSource.Monotonic.markNow()
      val results =
        scraped(agent(scrapeTimeoutSecs = 1)) { _, _, _ ->
          try {
            Thread.sleep(30_000)
          } catch (e: InterruptedException) {
            interrupted.set(true)
            throw e
          }
          TEXT_FORMAT
        }

      results.srStatusCode shouldBe 408
      results.scrapeCounterMsg shouldBe "timed_out"
      started.elapsedNow() shouldBeLessThan 10.seconds
      // The scrape answers whether or not the call it gave up on has ended, which the interrupt has it do.
      eventually(5.seconds) { interrupted.get().shouldBeTrue() }
    }

    // The source counted as stuck from the instant its scrape timed out, before the interrupt could end the call, so a
    // scrape waiting for its turn behind that one was refused, though the source had stopped or was about to.
    "a scrape right after one that timed out should be answered, when the source ends at the interrupt" {
      val calls = AtomicInteger()
      val agent = agent(scrapeTimeoutSecs = 5)
      agent.pathManager.registerPath(
        "metrics",
        IN_PROCESS_TARGET,
        metricsSource = { _, _, out ->
          if (calls.incrementAndGet() % 2 == 1)
            try {
              Thread.sleep(30_000)
            } finally {
              // What a source may do as it ends, such as closing a connection
              Thread.sleep(10)
            }
          out.write(BODY.toByteArray())
          TEXT_FORMAT
        },
      )
      val service = AgentHttpService(agent)
      try {
        repeat(5) {
          service.fetchScrapeUrl(request(timeout = 100.milliseconds)).srStatusCode shouldBe 408
          service.stuckSourceCount shouldBe 0
          service.fetchScrapeUrl(request()).srStatusCode shouldBe 200
        }
        calls.get() shouldBe 10
      } finally {
        service.close()
      }
    }

    // A source stuck in a call that ignores interrupts, such as a socket read, mustn't hold its scrape, the agent's
    // other scrapes, or its shutdown (the next test): the scrape times out on time, another path's source still
    // answers, and the source isn't called again until it returns.
    "a source that ignores the timeout's interrupt should time out, leave other paths served, and not be called again" {
      val release = CountDownLatch(1)
      val calls = AtomicInteger()
      val agent = agent(scrapeTimeoutSecs = 1)
      agent.pathManager.registerPath("metrics", IN_PROCESS_TARGET, metricsSource = stuckSource(release, calls))
      agent.pathManager.registerPath(
        OTHER_PATH,
        IN_PROCESS_TARGET,
        metricsSource = { _, _, out ->
          out.write("other_metric 1\n".toByteArray())
          TEXT_FORMAT
        },
      )
      val service = AgentHttpService(agent)
      try {
        val started = TimeSource.Monotonic.markNow()
        service.fetchScrapeUrl(request()).srStatusCode shouldBe 408
        started.elapsedNow() shouldBeLessThan 5.seconds

        // The stuck call holds a thread of its own, so another path's source, called on another, answers while it's
        // stuck, rather than waiting behind it until its own scrape times out.
        val other = service.fetchScrapeUrl(request(path = OTHER_PATH))
        other.srStatusCode shouldBe 200
        other.srContentAsText shouldContain "other_metric 1"
        release.count shouldBe 1L

        val refused = service.fetchScrapeUrl(request())
        refused.srStatusCode shouldBe 503
        refused.srFailureReason shouldContain "hasn't returned"
        calls.get() shouldBe 1

        release.countDown()
        eventually(5.seconds) { service.fetchScrapeUrl(request()).srStatusCode shouldBe 200 }
      } finally {
        release.countDown()
        service.close()
      }
    }

    // A source may be called by overlapping scrapes, two of Prometheus's or one and a Scrape now. With two of its
    // calls abandoned, the one that answered the interrupt cleared the mark the other, still stuck, had set, so the
    // source was called again, and each abandoned call held another thread. Which call sticks is the request's to say,
    // by the family it names: the two calls start on threads of their own, in either order.
    "a source shouldn't be called again until every call its scrapes gave up on has returned" {
      val release = CountDownLatch(1)
      val calls = AtomicInteger()
      val agent = agent(scrapeTimeoutSecs = 5)
      val source =
        MetricsSource { _, names, out ->
          calls.incrementAndGet()
          when {
            // Ignores the interrupt, as a socket read does
            STUCK in names -> stuckSource(release).write("", [], out)

            // Ends at the interrupt
            INTERRUPTIBLE in names -> Thread.sleep(30_000)

            else -> out.write(BODY.toByteArray())
          }
          TEXT_FORMAT
        }
      agent.pathManager.registerPath("metrics", IN_PROCESS_TARGET, metricsSource = source)
      val service = AgentHttpService(agent)
      try {
        // The stuck call's scrape gives up first, then the other's, whose call returns at the interrupt.
        coroutineScope {
          val stuck =
            async { service.fetchScrapeUrl(request(params = "name%5B%5D=$STUCK", timeout = 500.milliseconds)) }
          val interrupted =
            async { service.fetchScrapeUrl(request(params = "name%5B%5D=$INTERRUPTIBLE", timeout = 1500.milliseconds)) }
          stuck.await().srStatusCode shouldBe 408
          interrupted.await().srStatusCode shouldBe 408
        }
        calls.get() shouldBe 2

        val refused = service.fetchScrapeUrl(request())
        refused.srStatusCode shouldBe 503
        refused.srFailureReason shouldContain "hasn't returned"
        calls.get() shouldBe 2

        release.countDown()
        eventually(5.seconds) { service.fetchScrapeUrl(request()).srStatusCode shouldBe 200 }
      } finally {
        release.countDown()
        service.close()
      }
    }

    // agent_stuck_sources reports how many sources have a call their scrape gave up on that hasn't returned: one
    // source, however many of its calls are stuck, until the last returns.
    "a source should count as stuck while a call its scrape gave up on hasn't returned, and not once it has" {
      val release = CountDownLatch(1)
      val agent = agent(scrapeTimeoutSecs = 1)
      agent.pathManager.registerPath("metrics", IN_PROCESS_TARGET, metricsSource = stuckSource(release))
      val service = AgentHttpService(agent)
      try {
        service.stuckSourceCount shouldBe 0

        service.fetchScrapeUrl(request()).srStatusCode shouldBe 408
        service.stuckSourceCount shouldBe 1
        // Refused while stuck, so no second call is abandoned
        service.fetchScrapeUrl(request()).srStatusCode shouldBe 503
        service.stuckSourceCount shouldBe 1

        release.countDown()
        eventually(5.seconds) { service.stuckSourceCount shouldBe 0 }
      } finally {
        release.countDown()
        service.close()
      }
    }

    // The agent's shutdown closes the service, which cancels the source's call and waits for none of it: a call that
    // ignores the interrupt holds only its own thread, so the agent stops while the call is still stuck.
    "a source that ignores the timeout's interrupt shouldn't hold the agent's shutdown" {
      val release = CountDownLatch(1)
      val agent = agent(scrapeTimeoutSecs = 1)
      agent.pathManager.registerPath("metrics", IN_PROCESS_TARGET, metricsSource = stuckSource(release))
      val service = AgentHttpService(agent)
      try {
        service.fetchScrapeUrl(request()).srStatusCode shouldBe 408

        val closing = TimeSource.Monotonic.markNow()
        service.close()
        closing.elapsedNow() shouldBeLessThan 5.seconds
        // Closed while the call was still stuck, not once the daemon thread let it go
        release.count shouldBe 1L
      } finally {
        release.countDown()
        service.close()
      }
    }

    // A host's metrics code can throw an Error, such as a Kotlin TODO() or a NoSuchMethodError from a library's
    // version: it fails the scrape, as an exception does, and the agent goes on.
    "a source that throws an Error should fail only its scrape" {
      val results = scraped { _, _, _ -> throw NotImplementedError("gauge not done") }

      results.srStatusCode shouldBe 503
      results.srFailureReason shouldContain "NotImplementedError: gauge not done"
      results.scrapeCounterMsg shouldBe "failure"
    }

    // An Error with no message, such as a bare AssertionError, or with a blank one, is named by its class alone, not
    // "AssertionError: null" or "AssertionError: ".
    "a source that throws an Error without a message should fail its scrape naming the Error's class" {
      [AssertionError(), AssertionError(""), AssertionError("  ")].forEach { error ->
        scraped { _, _, _ -> throw error }.srFailureReason shouldBe "IOException - The source threw AssertionError"
      }
    }

    // A VirtualMachineError leaves the JVM unfit to go on, so it's the one thing a source throws that doesn't fail only
    // its scrape, as any other Error does (above): it propagates, as it does from a target's fetch
    // (AgentHttpServiceTest).
    "a source that throws a VirtualMachineError should let it propagate, not fail only its scrape" {
      [OutOfMemoryError("source heap exhausted"), StackOverflowError("source recursed")].forEach { error ->
        val thrown = shouldThrow<VirtualMachineError> { scraped { _, _, _ -> throw error } }

        thrown::class shouldBe error::class
        thrown.message shouldBe error.message
      }
    }

    // Thrown by the source itself, as CompletableFuture.join() or BlockingQueue.take() can, not by the scrape's
    // timeout.
    "a source that throws its own CancellationException or InterruptedException should fail its scrape" {
      [
        java.util.concurrent.CancellationException("future cancelled"),
        InterruptedException("take interrupted"),
      ].forEach { thrown ->
        val results = scraped { _, _, _ -> throw thrown }

        results.srStatusCode shouldBe 503
        results.srFailureReason shouldContain "${thrown::class.simpleName}: ${thrown.message}"
      }
    }

    // A source may catch the cap's IOException, as code that writes to a stream it doesn't own can, or wrap it in its
    // own and throw that. The cap is recorded as it throws, so the scrape is refused all the same: relying on the
    // exception alone, a swallowed one served the part written before the cap as a whole body, and a wrapped one failed
    // the scrape as a broken source.
    "a source that swallows or wraps the size cap's exception should have its scrape refused all the same" {
      fun writePastTheCap(out: OutputStream) {
        val chunk = ByteArray(64 * 1024) { 'a'.code.toByte() }
        repeat(100) { out.write(chunk) }
      }
      val swallowing =
        MetricsSource { _, _, out ->
          try {
            writePastTheCap(out)
          } catch (_: IOException) {
            // Swallowed, the part written so far left as the body
          }
          TEXT_FORMAT
        }
      val wrapping =
        MetricsSource { _, _, out ->
          try {
            writePastTheCap(out)
          } catch (e: IOException) {
            throw IllegalStateException("registry write failed", e)
          }
          TEXT_FORMAT
        }

      [swallowing, wrapping].forEach { source ->
        scraped(agent(maxContentLengthMBytes = 1), source = source).apply {
          srStatusCode shouldBe 413
          srValidResponse.shouldBeFalse()
          srFailureReason shouldContain "maximum"
          scrapeCounterMsg shouldBe "unsuccessful"
        }
      }
    }

    "a source that writes a byte at a time should be stopped at maxContentLengthMBytes too" {
      var written = 0L
      val results =
        scraped(agent(maxContentLengthMBytes = 1)) { _, _, out ->
          repeat(2 * 1024 * 1024) {
            out.write('a'.code)
            written++
          }
          TEXT_FORMAT
        }

      results.srStatusCode shouldBe 413
      written shouldBe 1024L * 1024
    }

    // The docs site's worker, which serves its registry in-process: it does its work whether or not the agent starts,
    // as where the tests run, with no PROMETHEUS_PROXY. RegistryMetricsSourceTest covers what a registry source writes.
    "the docs site's worker should do its work, in Kotlin and in Java" {
      val ran = mutableListOf<String>()

      runWorker(version = "1.0") { ran += "Kotlin" }
      EmbeddedAgentSourceJavaExample.runWorker("1.0") { ran += "Java" }

      ran shouldBe ["Kotlin", "Java"]
    }

    // As for a URL: a click on the dashboard's Scrape now isn't a scrape Prometheus made.
    "a dashboard fetch of an in-process path should go through its source, filtered, and count nothing" {
      val agent = agent()
      val filter = agent.pathManager.filtersByPath.getValue("metrics")
      val service = AgentHttpService(agent)

      val results =
        try {
          service.fetchForDashboard(IN_PROCESS_TARGET, filter, 5.seconds) { _, _, out ->
            out.write(BODY.toByteArray())
            TEXT_FORMAT
          }
        } finally {
          service.close()
        }

      results.srStatusCode shouldBe 200
      results.srContentAsText shouldContain "kept_metric"
      results.srContentAsText shouldNotContain "denied_metric"
      filter.linesDropped shouldBe 0
      verify(exactly = 0) { agent.updateScrapeCounter(any()) }
      verify(exactly = 0) { agent.metrics(any()) }
    }
  }

  private companion object {
    const val PROTOBUF = "application/vnd.google.protobuf;proto=io.prometheus.client.MetricFamily;encoding=delimited"
    const val OPEN_METRICS = "application/openmetrics-text; version=1.0.0; charset=utf-8"
    const val TEXT_FORMAT = "text/plain; version=0.0.4; charset=utf-8"

    // A second in-process path, beside /metrics
    const val OTHER_PATH = "other_metrics"

    // The families a request names (name[]) to have the source's call stick, ignoring the interrupt, or end at it
    const val STUCK = "stuck"
    const val INTERRUPTIBLE = "interruptible"

    // The threads a source writes from at once, and the single-byte writes each makes
    const val WRITERS = 8
    const val WRITES = 5_000

    val BODY =
      """
      # TYPE kept_metric gauge
      kept_metric 1
      # TYPE denied_metric gauge
      denied_metric 2

      """.trimIndent()
  }
}
