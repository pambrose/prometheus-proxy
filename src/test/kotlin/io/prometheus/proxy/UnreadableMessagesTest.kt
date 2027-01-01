@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import ch.qos.logback.classic.Level
import io.grpc.Attributes
import io.grpc.CallOptions
import io.grpc.ClientCall
import io.grpc.Codec
import io.grpc.CompressorRegistry
import io.grpc.Context
import io.grpc.Grpc
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.Status
import io.grpc.netty.NettyChannelBuilder
import io.grpc.reflection.v1.ServerReflectionGrpc
import io.grpc.stub.MetadataUtils
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import io.prometheus.Proxy
import io.prometheus.agent.AgentTokenClientInterceptor
import io.prometheus.common.DefaultObjects.EMPTY_INSTANCE
import io.prometheus.common.GrpcConstants.MAX_INBOUND_MESSAGE_BYTES
import io.prometheus.common.GrpcConstants.META_AGENT_ID_KEY
import io.prometheus.common.KeyedThrottle
import io.prometheus.common.TestPorts.UNREADABLE_MESSAGES_GRPC_PORT
import io.prometheus.common.captureLogs
import io.prometheus.common.proxyOptions
import io.prometheus.grpc.ProxyServiceGrpc
import io.prometheus.grpc.ProxyServiceGrpcKt.ProxyServiceCoroutineStub
import io.prometheus.grpc.agentInfo
import io.prometheus.grpc.heartBeatRequest
import io.prometheus.grpc.registerAgentRequest
import io.prometheus.grpc.registerPathRequest
import io.prometheus.proxy.AgentAuthManager.AuthEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Handler
import java.util.logging.LogRecord
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import java.util.logging.Logger as JulLogger

// What becomes of a message gRPC can't read, over Netty, since gRPC's in-process transport has neither a limit on a
// message's size nor compression, and of its call with the interceptor alone.
class UnreadableMessagesTest : StringSpec() {
  init {
    // When a method's marshaller throws, gRPC logs it at SEVERE, with a stack trace, and ends the call with UNKNOWN
    listOf(false, true).forEach { filterDisabled ->
      val setting = if (filterDisabled) "off" else "on"

      "every method should refuse a message that isn't protobuf, and go on, with the transport filter $setting" {
        withProxy(filterDisabled) { proxy, channel ->
          val agent = Agent(channel, filterDisabled)
          val agentId = agent.connect()
          val context = proxy.agentContextManager.getAgentContext(agentId).shouldNotBeNull()
          delay(300.milliseconds)
          val inactivity = context.inactivityDuration

          val methods =
            ProxyServiceGrpc.getServiceDescriptor().methods + ServerReflectionGrpc.getServerReflectionInfoMethod()
          var grpcLines: List<LogRecord> = []
          val events =
            captureLogs<UnreadableMessages>(Level.DEBUG) {
              grpcLines =
                watchGrpc(SERIALIZING_EXECUTOR) {
                  methods.forEach { method ->
                    // With the filter on, that stream refuses an agent granted no relay before it reads a message
                    val expected =
                      if (!filterDisabled && method.bareMethodName == "writeDashboardUpdatesToProxy")
                        [Status.Code.INTERNAL, Status.Code.FAILED_PRECONDITION]
                      else
                        [Status.Code.INTERNAL]
                    withClue(method.fullMethodName) {
                      channel.endOf(method, NOT_PROTOBUF).code shouldBeIn expected
                    }
                  }
                }
            }

          grpcLines.map { it.message }.shouldBeEmpty()
          events.first().level shouldBe Level.WARN
          events.first().formattedMessage shouldContain "call from 127.0.0.1 (identity 'team_a')"
          // None was a sign of the agent, whose calls go on, over the same connection
          context.inactivityDuration shouldBeGreaterThan inactivity
          agent.stub.sendHeartBeat(heartBeatRequest { this.agentId = agentId }).valid.shouldBeTrue()
          agent.registerPath(agentId, "metrics").shouldBeTrue()
        }
      }
    }

    // The stream's limit reads a compressed update to learn its size, and fails with the decompression's IOException
    "a compressed message that can't be decompressed should be refused as one that isn't protobuf is" {
      withProxy(filterDisabled = true) { _, channel ->
        val grpcLines =
          watchGrpc(SERIALIZING_EXECUTOR) {
            [ProxyServiceGrpc.getWriteDashboardUpdatesToProxyMethod(), ProxyServiceGrpc.getSendHeartBeatMethod()]
              .forEach { method ->
                withClue(method.fullMethodName) {
                  channel.endOf(method, NOT_PROTOBUF, compression = "gzip").code shouldBe Status.Code.INTERNAL
                }
              }
          }

        grpcLines.map { it.message }.shouldBeEmpty()
      }
    }

    // gRPC ends such a call itself, and takes its handler's own close for an error of the connection
    "a message past the agent port's limit should end its call alone, not its connection's others" {
      withProxy(filterDisabled = false) { proxy, channel ->
        val agent = Agent(channel, filterDisabled = false)
        val agentId = agent.connect()
        val context = proxy.agentContextManager.getAgentContext(agentId).shouldNotBeNull()
        coroutineScope {
          val scrapeIds = CopyOnWriteArrayList<Long>()
          val requests =
            async {
              val stream = agent.stub.readRequestsFromProxy(agentInfo { this.agentId = agentId })
              runCatching { stream.onEach { scrapeIds += it.scrapeId }.collect() }
            }
          val scrape = ScrapeRequestWrapper(context, "metrics", "", "", null, false)
          proxy.scrapeRequestManager.tryAddToScrapeRequestMap(scrape, maxInFlight = 100)
          context.writeScrapeRequest(scrape)
          eventually(5.seconds) { scrapeIds.toList() shouldBe [scrape.scrapeId] }

          [ProxyServiceGrpc.getSendHeartBeatMethod(), ProxyServiceGrpc.getWriteResponsesToProxyMethod()]
            .forEach { method ->
              withClue(method.fullMethodName) {
                val tooLarge = ByteArray(MAX_INBOUND_MESSAGE_BYTES + 1)
                channel.endOf(method, tooLarge).code shouldBe Status.Code.RESOURCE_EXHAUSTED
                withTimeoutOrNull(1.seconds) { requests.await() }.shouldBeNull()
              }
            }

          agent.connect() shouldBe agentId
          requests.cancel()
        }
      }
    }

    "a call should end once, its handler told, and hear nothing of the handler's own close" {
      val call = callFrom("10.9.9.9")
      val handler = RecordingHandler()
      val listener = UnreadableMessages().interceptCall(call, Metadata(), handler)

      listener.onMessage(unreadable())
      listener.onMessage(unreadable())
      handler.call.close(Status.CANCELLED, Metadata())

      verify(exactly = 1) { call.close(any(), any()) }
      verify { call.close(match { it.code == Status.Code.INTERNAL }, any()) }
      handler.told shouldBe ["cancel"]
    }

    "a call gRPC has ended should hear nothing of its handler's close, and any other should" {
      val ended = callFrom("10.9.9.9")
      val handlerOfEnded = RecordingHandler()
      UnreadableMessages().interceptCall(ended, Metadata(), handlerOfEnded).onCancel()
      handlerOfEnded.call.close(Status.CANCELLED, Metadata())

      verify(exactly = 0) { ended.close(any(), any()) }
      handlerOfEnded.told shouldBe ["cancel"]

      val answered = callFrom("10.9.9.9")
      val handler = RecordingHandler()
      val beat = heartBeatRequest { agentId = "1" }
      UnreadableMessages().interceptCall(answered, Metadata(), handler).onMessage(beat)
      handler.call.close(Status.NOT_FOUND, Metadata())

      verify(exactly = 1) { answered.close(Status.NOT_FOUND, any()) }
      handler.told shouldBe [beat]
    }

    "a refused message should be logged at WARN at most once a minute for each host and identity" {
      val time = TestTimeSource()
      val interceptor = UnreadableMessages(KeyedThrottle.forWarnings(time))

      fun refuse(
        host: String,
        identity: String,
      ) {
        val caller = AgentIdentity(name = identity, tokenDigest = ByteArray(0), pathGlobs = [])
        Context.current().withValue(AgentAuthManager.AGENT_IDENTITY_KEY, caller).run {
          interceptor.interceptCall(callFrom(host), Metadata(), RecordingHandler()).onMessage(unreadable())
        }
      }

      val events =
        captureLogs<UnreadableMessages>(Level.DEBUG) {
          repeat(3) { refuse("10.9.9.9", "team_a") }
          refuse("10.9.9.9", "team_b")
          refuse("10.8.8.8", "team_a")
          time += 1.minutes
          refuse("10.9.9.9", "team_a")
        }

      fun line(from: String) =
        "Refused a sendHeartBeat() call from $from, whose message gRPC can't read: INTERNAL: " +
          "Invalid protobuf byte sequence"
      events.map { it.level to it.formattedMessage } shouldBe
        [
          Level.WARN to line("10.9.9.9 (identity 'team_a')"),
          Level.DEBUG to line("10.9.9.9 (identity 'team_a')"),
          Level.DEBUG to line("10.9.9.9 (identity 'team_a')"),
          Level.WARN to line("10.9.9.9 (identity 'team_b')"),
          Level.WARN to line("10.8.8.8 (identity 'team_a')"),
          Level.WARN to line("10.9.9.9 (identity 'team_a')"),
        ]
    }
  }

  // An agent of [channel], as the proxy sees one.
  private class Agent(
    channel: ManagedChannel,
    private val filterDisabled: Boolean,
  ) {
    private val headers = AtomicReference<Metadata>()
    val stub: ProxyServiceCoroutineStub =
      ProxyServiceCoroutineStub(channel)
        .withInterceptors(MetadataUtils.newCaptureMetadataInterceptor(headers, AtomicReference()))

    // Connects and registers, and returns the ID the proxy gave it
    suspend fun connect(): String {
      val id =
        if (filterDisabled) {
          stub.connectAgentWithTransportFilterDisabled(EMPTY_INSTANCE).agentId
        } else {
          stub.connectAgent(EMPTY_INSTANCE)
          headers.get().get(META_AGENT_ID_KEY).shouldNotBeNull()
        }
      val request =
        registerAgentRequest {
          agentId = id
          launchId = "launch-1"
          agentName = "agent"
        }
      stub.registerAgent(request).valid.shouldBeTrue()
      return id
    }

    suspend fun registerPath(
      agentId: String,
      path: String,
    ): Boolean =
      stub
        .registerPath(
          registerPathRequest {
            this.agentId = agentId
            this.path = path
          },
        ).valid
  }

  // A call's handler, which keeps the call it was given and what its listener is told.
  private class RecordingHandler : ServerCallHandler<Any, Any> {
    lateinit var call: ServerCall<Any, Any>
    val told = mutableListOf<Any>()

    override fun startCall(
      call: ServerCall<Any, Any>,
      headers: Metadata,
    ): ServerCall.Listener<Any> {
      this.call = call
      return object : ServerCall.Listener<Any>() {
        override fun onMessage(message: Any) {
          told += message
        }

        override fun onCancel() {
          told += "cancel"
        }
      }
    }
  }

  companion object {
    private const val TOKEN = "token-a"
    private const val SERIALIZING_EXECUTOR = "io.grpc.internal.SerializingExecutor"

    // A field's tag that never ends, which no message starts with
    private val NOT_PROTOBUF = ByteArray(3) { 0xff.toByte() }

    @Suppress("UNCHECKED_CAST")
    private fun callFrom(host: String): ServerCall<Any, Any> =
      mockk(relaxed = true) {
        every { methodDescriptor } returns ProxyServiceGrpc.getSendHeartBeatMethod() as MethodDescriptor<Any, Any>
        every { attributes } returns
          Attributes.newBuilder().set(Grpc.TRANSPORT_ATTR_REMOTE_ADDR, InetSocketAddress(host, 40000)).build()
      }

    // A heartbeat that isn't protobuf, as gRPC gets it from the method of a service that's marked()
    private fun unreadable(): Any {
      val service = UnreadableMessages.marked(ProxyServiceImpl(mockk(relaxed = true)).bindService())
      val method = service.getMethod(ProxyServiceGrpc.getSendHeartBeatMethod().fullMethodName).methodDescriptor
      return method.parseRequest(ByteArrayInputStream(NOT_PROTOBUF)).shouldNotBeNull()
    }

    // Runs [block], and returns what gRPC logged meanwhile to [loggerName], through java.util.logging.
    private suspend fun watchGrpc(
      loggerName: String,
      block: suspend () -> Unit,
    ): List<LogRecord> {
      val records = CopyOnWriteArrayList<LogRecord>()
      val handler =
        object : Handler() {
          override fun publish(record: LogRecord) {
            records += record
          }

          override fun flush() = Unit

          override fun close() = Unit
        }
      val logger = JulLogger.getLogger(loggerName)
      logger.addHandler(handler)
      try {
        block()
      } finally {
        logger.removeHandler(handler)
      }
      return records
    }

    // How a call of [method] that sends [message] as it is ends.
    private suspend fun ManagedChannel.endOf(
      method: MethodDescriptor<*, *>,
      message: ByteArray,
      compression: String? = null,
    ): Status {
      val raw = method.toBuilder(Bytes, Bytes).build()
      val options = CallOptions.DEFAULT.run { if (compression == null) this else withCompression(compression) }
      val call = newCall(raw, options)
      val ended = CompletableDeferred<Status>()
      val listener =
        object : ClientCall.Listener<ByteArray>() {
          override fun onClose(
            status: Status,
            trailers: Metadata,
          ) {
            ended.complete(status)
          }
        }
      call.start(listener, Metadata())
      call.request(1)
      call.setMessageCompression(compression != null)
      call.sendMessage(message)
      call.halfClose()
      return withTimeout(10.seconds) { ended.await() }
    }

    // Runs [block] with a proxy that serves reflection and agent screens, and takes TOKEN, and a channel that sends it.
    private suspend fun withProxy(
      filterDisabled: Boolean,
      block: suspend (Proxy, ManagedChannel) -> Unit,
    ) {
      val options =
        proxyOptions(
          [
            "-Dproxy.transportFilterDisabled=$filterDisabled",
            "-Dproxy.reflectionDisabled=false",
            "-Dproxy.dashboard.enabled=true",
            "-Dproxy.dashboard.agentScreens=true",
          ],
        )
      val proxy =
        spyk(Proxy(options, inProcessServerName = "unreadable-messages-unused", testMode = true)) {
          every { isStartingOrRunning } returns true
          every { agentAuthManager } returns AgentAuthManager.create([AuthEntry("team_a", TOKEN, ["*"])], "")
        }
      val service = ProxyGrpcService(proxy, port = UNREADABLE_MESSAGES_GRPC_PORT)
      service.startAsync().awaitRunning()
      val channel =
        NettyChannelBuilder
          .forAddress("127.0.0.1", UNREADABLE_MESSAGES_GRPC_PORT)
          .usePlaintext()
          .compressorRegistry(CompressorRegistry.newEmptyInstance().apply { register(DamagedGzip) })
          .intercept(AgentTokenClientInterceptor(TOKEN))
          .build()
      try {
        withTimeout(60.seconds) { block(proxy, channel) }
      } finally {
        channel.shutdownNow()
        service.stopAsync().awaitTerminated()
      }
    }
  }

  // Messages sent and read as they are.
  private object Bytes : MethodDescriptor.Marshaller<ByteArray> {
    override fun stream(value: ByteArray): InputStream = ByteArrayInputStream(value)

    override fun parse(stream: InputStream): ByteArray = stream.readAllBytes()
  }

  // Gzip's header, then the message as it is, which doesn't unzip.
  private object DamagedGzip : Codec {
    override fun getMessageEncoding() = "gzip"

    override fun decompress(inputStream: InputStream) = inputStream

    override fun compress(os: OutputStream): OutputStream {
      os.write(byteArrayOf(0x1f, 0x8b.toByte(), 8, 0, 0, 0, 0, 0, 0, 0))
      return FilterOutputStream(os)
    }
  }
}
