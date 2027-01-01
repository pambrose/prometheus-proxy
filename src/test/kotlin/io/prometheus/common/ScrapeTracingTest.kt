@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import brave.Span
import brave.Tracing
import brave.handler.MutableSpan
import brave.propagation.TraceContext
import brave.propagation.TraceContextOrSamplingFlags
import brave.propagation.TraceIdContext
import brave.rpc.RpcClientRequest
import com.pambrose.common.dsl.GrpcDsl.channel
import com.pambrose.common.dsl.GrpcDsl.server
import io.grpc.Metadata
import io.grpc.Metadata.ASCII_STRING_MARSHALLER
import io.grpc.ServerInterceptors
import io.grpc.stub.MetadataUtils.newAttachHeadersInterceptor
import io.grpc.stub.StreamObserver
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.spyk
import io.mockk.verify
import io.prometheus.common.ScrapeTracing.Companion.FETCH_SPAN
import io.prometheus.common.ScrapeTracing.Companion.FORWARD_SPAN
import io.prometheus.common.ScrapeTracing.Companion.SCRAPE_SPAN
import io.prometheus.common.ScrapeTracing.Companion.endedAs
import io.prometheus.common.ScrapeTracing.Companion.traced
import io.prometheus.grpc.HeartBeatRequest
import io.prometheus.grpc.HeartBeatResponse
import io.prometheus.grpc.ProxyServiceGrpc
import io.prometheus.grpc.RegisterPathRequest
import io.prometheus.grpc.RegisterPathResponse
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

// Scrapes ride long-lived gRPC streams, whose spans show a connection, not a scrape, so the proxy and the agent trace
// each scrape themselves: the proxy's scrape span, a forward span for each agent, and the agent's fetch span, which
// joins the proxy's trace through the context the proxy sends with the request.
class ScrapeTracingTest : StringSpec() {
  private val finished = CopyOnWriteArrayList<MutableSpan>()

  // A ScrapeTracing at [sampleRate] whose finished spans land in [finished].
  private fun scrapeTracing(sampleRate: Double): ScrapeTracing {
    finished.clear()
    return collectingScrapeTracing(finished, sampleRate)
  }

  // A scrape's three spans, as the proxy and the agent make them: the scrape, its forward to an agent, and the agent's
  // fetch, joined through the context the proxy sends. Each is finished, innermost first, and returned outermost first.
  private fun ScrapeTracing.scrapeTrace(): List<Span> {
    val scrape = newTrace(SCRAPE_SPAN)
    val forward = newChild(scrape.context(), FORWARD_SPAN)
    val fetch = joined(contextOf(forward), FETCH_SPAN)
    [fetch, forward, scrape].forEach(Span::finish)
    return [scrape, forward, fetch]
  }

  // Whether a new scrape's trace is kept; its span is dropped, never reported.
  private fun ScrapeTracing.keepsTrace(): Boolean = newTrace(SCRAPE_SPAN).apply(Span::abandon).isNoop.not()

  // A gRPC call to [method], as the sampler sees it.
  private fun call(method: String) =
    object : RpcClientRequest() {
      override fun method() = method

      override fun service() = "io.prometheus.grpc.ProxyService"

      override fun unwrap() = this
    }

  // Serves a stand-in ProxyService in-process behind [scrapeTracing]'s server interceptor, as the proxy's agent port
  // serves the real one, makes one call with [call], sending [headers] in its metadata, as an agent's tracing or any
  // caller can, and returns the trace context the call was served in, that of the span the interceptor began for it,
  // which is reported only when sampled. [brave] is the Tracing [scrapeTracing] was built on.
  private fun servedContext(
    brave: Tracing,
    scrapeTracing: ScrapeTracing,
    headers: Map<String, String>,
    call: (ProxyServiceGrpc.ProxyServiceBlockingStub) -> Unit,
  ): TraceContext {
    val served = AtomicReference<TraceContext>()

    fun <T> answer(
      response: T,
      observer: StreamObserver<T>,
    ) {
      served.set(brave.currentTraceContext().get())
      observer.onNext(response)
      observer.onCompleted()
    }

    val service =
      object : ProxyServiceGrpc.ProxyServiceImplBase() {
        override fun sendHeartBeat(
          request: HeartBeatRequest,
          observer: StreamObserver<HeartBeatResponse>,
        ) = answer(HeartBeatResponse.getDefaultInstance(), observer)

        override fun registerPath(
          request: RegisterPathRequest,
          observer: StreamObserver<RegisterPathResponse>,
        ) = answer(RegisterPathResponse.getDefaultInstance(), observer)
      }
    val name = "scrape-tracing-test-${System.nanoTime()}"
    val server =
      server(inProcessServerName = name) {
        addService(ServerInterceptors.intercept(service, scrapeTracing.grpcTracing.newServerInterceptor()))
      }.start()
    val channel = channel(inProcessServerName = name) {}
    val metadata =
      Metadata().apply { headers.forEach { (key, value) -> put(Metadata.Key.of(key, ASCII_STRING_MARSHALLER), value) } }
    try {
      call(ProxyServiceGrpc.newBlockingStub(channel).withInterceptors(newAttachHeadersInterceptor(metadata)))
    } finally {
      channel.shutdownNow()
      server.shutdownNow()
    }
    return checkNotNull(served.get()) { "The call was served in no trace" }
  }

  init {
    "a scrape's spans should form one trace, the agent's joining the proxy's through the context it sends" {
      scrapeTracing(1.0).use { tracing ->
        tracing.scrapeTrace()

        finished.map { it.name() } shouldBe [FETCH_SPAN, FORWARD_SPAN, SCRAPE_SPAN]
        val (fetchSpan, forwardSpan, scrapeSpan) = finished
        finished.map { it.traceId() }.distinct() shouldBe [scrapeSpan.traceId()]
        scrapeSpan.parentId().shouldBeNull()
        forwardSpan.parentId() shouldBe scrapeSpan.id()
        fetchSpan.parentId() shouldBe forwardSpan.id()
      }
    }

    // A proxy that doesn't keep a scrape's trace says so in the context it sends, and the agent keeps none either.
    "at a sample rate of 0, neither the proxy's spans nor the agent's that joins them should be kept" {
      scrapeTracing(0.0).use { tracing ->
        tracing.scrapeTrace().map { it.isNoop } shouldBe [true, true, true]
        finished shouldBe []
      }
    }

    // A proxy predating trace_context, or with tracing off, sends none: the agent begins a trace, kept at its own rate.
    "a context that carries no trace should begin one, kept at the sample rate" {
      scrapeTracing(1.0).use { tracing ->
        tracing.joined(emptyMap(), FETCH_SPAN).finish()
        finished.single().parentId().shouldBeNull()
      }
      scrapeTracing(0.0).use { tracing -> tracing.joined(emptyMap(), FETCH_SPAN).isNoop shouldBe true }
    }

    // Each trace is decided at random, so the share is a range, six standard deviations or more each way, but for 0 and
    // 1. A rate that isn't a whole percent is kept as it is: Brave's counting sampler cut 0.015 to 1%.
    "a sample rate should keep that share of scrapes" {
      [0.0 to 0..0, 0.015 to 1_250..1_750, 0.25 to 24_000..26_000, 1.0 to 100_000..100_000].forEach { (rate, share) ->
        scrapeTracing(rate).use { tracing ->
          withClue("rate $rate") { (1..100_000).count { tracing.keepsTrace() } shouldBeInRange share }
        }
      }
    }

    // Prometheus scrapes its targets in the same order each interval. Brave's counting sampler went through the same
    // hundred answers again and again, so with 10 paths each got the same 10 of them: at 0.1, some were never traced.
    "paths scraped in the same order each time should each be traced at the sample rate" {
      scrapeTracing(0.1).use { tracing ->
        val traced = IntArray(10)
        repeat(1_000) { traced.indices.forEach { path -> if (tracing.keepsTrace()) traced[path] += 1 } }

        withClue("traced of 1,000 scrapes of each path: ${traced.toList()}") {
          traced.forEach { it shouldBeInRange 40..180 }
        }
      }
    }

    // An idle agent heartbeats every few seconds, which buried the calls a trace is wanted for.
    "a heartbeat should never be sampled, and every other gRPC call at the sample rate" {
      ScrapeTracing.HEARTBEAT_METHOD shouldBe "sendHeartBeat"
      scrapeTracing(1.0).use { tracing ->
        tracing.rpcSampler.trySample(call(ScrapeTracing.HEARTBEAT_METHOD)) shouldBe false
        tracing.rpcSampler.trySample(call("registerAgent")) shouldBe true
      }
      scrapeTracing(0.0).use { tracing ->
        tracing.rpcSampler.trySample(call("registerAgent")) shouldBe false
      }
    }

    // The notices stream lasts as long as the connection and carries nothing a trace is wanted for.
    "the path notices stream should never be sampled" {
      ScrapeTracing.PATH_NOTICES_METHOD shouldBe "readPathNoticesFromProxy"
      scrapeTracing(1.0).use { tracing ->
        tracing.rpcSampler.trySample(call(ScrapeTracing.PATH_NOTICES_METHOD)) shouldBe false
      }
    }

    // The dashboard relay's streams last as long as the connection, and its updates are as frequent as a dashboard's.
    "the dashboard relay's streams should never be sampled" {
      ScrapeTracing.DASHBOARD_REQUESTS_METHOD shouldBe "readDashboardRequestsFromProxy"
      ScrapeTracing.DASHBOARD_UPDATES_METHOD shouldBe "writeDashboardUpdatesToProxy"
      scrapeTracing(1.0).use { tracing ->
        tracing.rpcSampler.trySample(call(ScrapeTracing.DASHBOARD_REQUESTS_METHOD)) shouldBe false
        tracing.rpcSampler.trySample(call(ScrapeTracing.DASHBOARD_UPDATES_METHOD)) shouldBe false
      }
    }

    // Brave's server handler keeps the sampling decision a call's trace headers carry, and consults the sampler only
    // when they carry none, so a caller that marked every call sampled, or debug, made the proxy trace every one,
    // heartbeats included, whatever its sample rate. The proxy decides each call it serves itself, and still joins the
    // caller's trace, so an honest agent's client span and the proxy's server span stay one trace.
    "a heartbeat whose metadata says sampled, or debug, should still not be traced" {
      val brave = Tracing.newBuilder().addSpanHandler(collectInto(finished)).build()
      ScrapeTracing(brave, 1.0).use { tracing ->
        [mapOf("b3" to "1"), mapOf("b3" to "d"), mapOf("x-b3-sampled" to "1"), mapOf("x-b3-flags" to "1")]
          .forEach { headers ->
            val served =
              servedContext(brave, tracing, headers) { it.sendHeartBeat(HeartBeatRequest.getDefaultInstance()) }
            withClue(headers) {
              served.sampled() shouldBe false
              served.debug() shouldBe false
            }
          }
      }
    }

    "a call's sampling should be the serving side's rate, whatever the caller's trace says, in the caller's trace" {
      val traceId = "463ac35c9f6413ad"
      val callerTrace = mapOf("x-b3-traceid" to traceId, "x-b3-spanid" to "a2fb4a1d1a96d312")

      [0.0 to "1", 1.0 to "0"].forEach { (sampleRate, callerSampled) ->
        val brave = Tracing.newBuilder().addSpanHandler(collectInto(finished)).build()
        ScrapeTracing(brave, sampleRate).use { tracing ->
          val served =
            servedContext(brave, tracing, callerTrace + ("x-b3-sampled" to callerSampled)) {
              it.registerPath(RegisterPathRequest.getDefaultInstance())
            }
          withClue("rate $sampleRate, caller's x-b3-sampled $callerSampled") {
            served.sampled() shouldBe (sampleRate == 1.0)
            served.traceIdString() shouldBe traceId
          }
        }
      }
    }

    // B3 extracts a trace context or sampling flags alone, never a trace ID alone, but each comes out undecided, with
    // its IDs and extra fields kept.
    "an extracted trace should lose its sampling decision and keep everything else" {
      val context = TraceContext.newBuilder().traceId(1L).spanId(2L).sampled(true).debug(true).build()
      val traceId = TraceIdContext.newBuilder().traceId(3L).sampled(true).build()

      ScrapeTracing.undecided(TraceContextOrSamplingFlags.create(context)).context().shouldNotBeNull().apply {
        sampled().shouldBeNull()
        debug() shouldBe false
        spanId() shouldBe 2L
      }
      ScrapeTracing.undecided(TraceContextOrSamplingFlags.newBuilder(traceId).addExtra("kept").build()).apply {
        traceIdContext().shouldNotBeNull().traceId() shouldBe 3L
        sampled().shouldBeNull()
        extra() shouldBe ["kept"]
      }
      ScrapeTracing.undecided(TraceContextOrSamplingFlags.DEBUG).sampled().shouldBeNull()
    }

    "a span should be tagged with its scrape's outcomes and status, and as an error unless every one succeeded" {
      scrapeTracing(1.0).use { tracing ->
        tracing.newTrace(SCRAPE_SPAN).endedAs(["success", "success"], 200).finish()
        tracing.newTrace(SCRAPE_SPAN).endedAs(["success", "timed_out", "timed_out"]).finish()

        val (succeeded, failed) = finished
        succeeded.tags() shouldBe mapOf("outcome" to "success", "http.status_code" to "200")
        succeeded.error().shouldBeNull()
        failed.tags() shouldBe mapOf("outcome" to "success,timed_out", "error" to "timed_out")
      }
    }

    // Every span's lifecycle goes through traced, so each ends the same way: what it ended with, a cancellation, or
    // the error that ended it.
    "traced should finish its span however the block ends, and run the block alone without one" {
      scrapeTracing(1.0).use { tracing ->
        tracing.newTrace(SCRAPE_SPAN).traced(ended = { tag("result", it) }) { "done" } shouldBe "done"
        shouldThrow<CancellationException> {
          tracing.newTrace(SCRAPE_SPAN).traced<Unit>(ended = {}) { throw CancellationException("hung up") }
        }
        shouldThrow<IllegalStateException> {
          tracing.newTrace(SCRAPE_SPAN).traced<Unit>(ended = {}) { error("broken") }
        }

        val (returned, cancelled, failed) = finished
        returned.tags() shouldBe mapOf("result" to "done")
        cancelled.tags() shouldBe mapOf("outcome" to ScrapeTracing.CANCELLED, "error" to ScrapeTracing.CANCELLED)
        failed.error().shouldNotBeNull().message shouldBe "broken"
      }
      (null as Span?).traced(ended = { error("not called") }) { 42 } shouldBe 42
    }

    "closing should close the process's tracing" {
      val tracing = spyk(Tracing.newBuilder().build())
      ScrapeTracing(tracing, 1.0).close()
      verify(exactly = 1) { tracing.close() }
    }

    // A call through the client interceptor reports its span where the process's own spans go, which an interceptor
    // built on a fresh Tracing wouldn't.
    "the gRPC interceptors' tracing should be built on the process's tracing" {
      finished.clear()
      val brave = Tracing.newBuilder().addSpanHandler(collectInto(finished)).build()
      ScrapeTracing(brave, 1.0).use { tracing ->
        servedContext(brave, tracing, emptyMap()) {
          it.withInterceptors(tracing.grpcTracing.newClientInterceptor())
            .registerPath(RegisterPathRequest.getDefaultInstance())
        }

        val client = finished.single { it.kind() == Span.Kind.CLIENT }
        client.name() shouldBe "${ProxyServiceGrpc.SERVICE_NAME}/registerPath"
      }
    }
  }
}
