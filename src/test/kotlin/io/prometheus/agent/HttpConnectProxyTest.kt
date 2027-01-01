@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import ch.qos.logback.classic.Level
import com.pambrose.common.dsl.GrpcDsl.server
import io.grpc.ManagedChannel
import io.grpc.Status.Code
import io.grpc.StatusException
import io.grpc.netty.NettyChannelBuilder
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.system.OverrideMode
import io.kotest.extensions.system.withSystemProperties
import io.kotest.extensions.system.withSystemProperty
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.prometheus.common.DefaultObjects.EMPTY_INSTANCE
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestPorts.PROXY_AGENT_PORT
import io.prometheus.common.Utils.HostPort
import io.prometheus.common.agentOptions
import io.prometheus.common.captureLogs
import io.prometheus.common.rootCause
import io.prometheus.common.shouldBeRejected
import io.prometheus.common.withConnectProxy
import io.prometheus.grpc.ProxyServiceGrpcKt.ProxyServiceCoroutineStub
import java.net.Authenticator
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.ProxySelector
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

// Which HTTP proxy the agent reaches each endpoint through, and what gRPC is told to dial. The variables can't be set
// in-process, so byEndpoint takes their lookup; AgentHttpProxyTest runs an agent through one.
class HttpConnectProxyTest : StringSpec() {
  private fun select(
    endpoints: List<HostPort> = [REMOTE],
    setting: String = "",
    env: Map<String, String> = emptyMap(),
    jvmRoutes: (HostPort) -> Boolean = { false },
  ) = HttpConnectProxy.byEndpoint(endpoints, setting, env::get, jvmRoutes)

  private fun withProxySelector(
    selector: ProxySelector?,
    block: () -> Unit,
  ) {
    val before = ProxySelector.getDefault()
    ProxySelector.setDefault(selector)
    try {
      block()
    } finally {
      ProxySelector.setDefault(before)
    }
  }

  private fun dialed(proxy: HttpConnectProxy?) = proxy.shouldNotBeNull().addressesFor(REMOTE).single()

  // Runs [block] with a channel to [endpoint] through an HTTP proxy at [address], whose name [lookUp] looks up, and
  // with a call on it, which gives how it failed: UNIMPLEMENTED once it reached a server, as none here has the method.
  private suspend fun withChannel(
    endpoint: HostPort,
    address: String,
    lookUp: (String) -> Array<InetAddress>,
    block: suspend (channel: ManagedChannel, call: suspend () -> StatusException) -> Unit,
  ) {
    val httpProxy = select([endpoint], setting = "http://$address").getValue(endpoint)
    val channel =
      NettyChannelBuilder
        .forAddress(endpoint.host, endpoint.port)
        .usePlaintext()
        .also { httpProxy.routeTo(endpoint, it, lookUp) }
        .build()
    try {
      block(channel) {
        shouldThrow<StatusException> {
          ProxyServiceCoroutineStub(channel).withDeadlineAfter(CALL_SECS, SECONDS).connectAgent(EMPTY_INSTANCE)
        }
      }
    } finally {
      channel.shutdownNow()
    }
  }

  // Runs [block] with the endpoint of a gRPC server that has no services.
  private suspend fun withServer(block: suspend (endpoint: HostPort) -> Unit) {
    val server = server(port = 0, bindAddress = LOOPBACK_HOST) {}.start()
    try {
      block(HostPort(LOOPBACK_HOST, server.port))
    } finally {
      server.shutdownNow()
    }
  }

  init {
    "with no setting and no variable, every endpoint should be dialed directly" {
      select().shouldBeEmpty()
      select(env = mapOf("HTTPS_PROXY" to " ", "https_proxy" to "")).shouldBeEmpty()
      // Neither names the proxy for a tunnel, as other programs read them
      select(env = mapOf("HTTP_PROXY" to HTTP_PROXY_URL, "ALL_PROXY" to HTTP_PROXY_URL)).shouldBeEmpty()
    }

    "gRPC should be told to tunnel to the endpoint through the proxy, with its login" {
      val address = dialed(select(setting = "http://agent:s%40c%2Bret+%3A%25@127.0.0.1:3128")[REMOTE])

      assertSoftly {
        address.proxyAddress shouldBe InetSocketAddress("127.0.0.1", 3128)
        // Unresolved, since the proxy resolves it: the agent's network often can't
        address.targetAddress shouldBe InetSocketAddress.createUnresolved(REMOTE.host, REMOTE.port)
        address.username shouldBe "agent"
        address.password shouldBe "s@c+ret+:%"
      }
    }

    "a proxy's URL should be read with or without a scheme, a login, a port, or a last slash" {
      assertSoftly {
        for ((url, spec, login) in listOf(
          Triple("http://127.0.0.1:3128", "127.0.0.1:3128", null),
          Triple("HTTP://127.0.0.1:3128/", "127.0.0.1:3128", null),
          Triple(" 127.0.0.1:3128 ", "127.0.0.1:3128", null),
          Triple("http://127.0.0.1", "127.0.0.1:80", null),
          Triple("http://[::1]:3128", "[::1]:3128", null),
          Triple("http://::1", "[::1]:80", null),
          Triple("agent@127.0.0.1:3128", "127.0.0.1:3128", "agent:"),
          // An @ or a / left as it is in a password
          Triple("http://agent:p@ss/word@127.0.0.1:3128", "127.0.0.1:3128", "agent:p@ss/word"),
        )) {
          withClue(url) {
            val proxy = select(setting = url)[REMOTE]
            "$proxy" shouldBe "$spec (agent.proxy.httpProxy)"
            dialed(proxy).let { address -> address.username?.let { "$it:${address.password}" } } shouldBe login
          }
        }
      }
      // java.net.URI finds no host in a Compose service's name with an underscore
      "${select(setting = "http://a:b@corp_proxy:3128")[REMOTE]}" shouldBe "corp_proxy:3128 (agent.proxy.httpProxy)"
    }

    "a URL the agent can't use should be refused by the setting's name, never quoting it" {
      assertSoftly {
        for ((url, why) in listOf(
          "https://agent:$SECRET@corp:3128" to "https://",
          "socks5://agent:$SECRET@corp:1080" to "socks5://",
          // No @, so the password stands where the port does
          "http://agent:$SECRET" to "host:port",
          // A password with a colon in it, which reads as an IPv6 address without its brackets
          "http://agent:$SECRET:x" to "host:port",
          "http://agent:$SECRET@" to "host:port",
          "http://agent:$SECRET@corp:0" to "host:port",
          "http://agent:$SECRET@corp:70000" to "host:port",
          "http://agent:$SECRET@corp:3128/path" to "host:port",
          "http://agent:$SECRET@corp proxy:3128" to "host:port",
          "http://agent:$SECRET%zz@corp:3128" to "%25",
          "http://a%3Ab:$SECRET@corp:3128" to "user name",
        )) {
          withClue(url) {
            val e = shouldThrow<IllegalArgumentException> { select(setting = url) }
            e.cause.shouldBeNull()
            e.message shouldContain "agent.proxy.httpProxy"
            e.message shouldContain why
            e.message.orEmpty() shouldNotContain SECRET
          }
        }
      }
    }

    "HTTPS_PROXY should apply in either case, the capitals first" {
      "${select(env = mapOf("HTTPS_PROXY" to HTTP_PROXY_URL))[REMOTE]}" shouldBe "corp:3128 (HTTPS_PROXY)"
      "${select(env = mapOf("https_proxy" to HTTP_PROXY_URL))[REMOTE]}" shouldBe "corp:3128 (https_proxy)"
      "${select(env = mapOf("https_proxy" to "lower:1", "HTTPS_PROXY" to "upper:2"))[REMOTE]}" shouldBe
        "upper:2 (HTTPS_PROXY)"
    }

    "HTTPS_PROXY should skip this machine and what NO_PROXY covers, endpoint by endpoint" {
      val env = mapOf("HTTPS_PROXY" to HTTP_PROXY_URL, "NO_PROXY" to "internal.net")
      val endpoints = ["localhost", "standby.internal.net"].map { HostPort(it, PROXY_AGENT_PORT) } + REMOTE

      select(endpoints, env = env).keys shouldBe setOf(REMOTE)
      select(endpoints, env = env - "NO_PROXY" + ("no_proxy" to "*")).shouldBeEmpty()
    }

    "the setting should win over HTTPS_PROXY, and apply to every endpoint, whatever NO_PROXY says" {
      val endpoints = [HostPort("localhost", PROXY_AGENT_PORT), REMOTE]
      val chosen =
        select(
          endpoints,
          setting = "http://chosen:8080",
          env = mapOf("HTTPS_PROXY" to HTTP_PROXY_URL, "NO_PROXY" to "*"),
          jvmRoutes = { true },
        )

      chosen.keys shouldBe endpoints.toSet()
      chosen.values.map { "$it" }.distinct() shouldBe ["chosen:8080 (agent.proxy.httpProxy)"]
    }

    "HTTPS_PROXY should leave an endpoint the JVM's own proxy settings cover to them" {
      select(env = mapOf("HTTPS_PROXY" to HTTP_PROXY_URL), jvmRoutes = { it == REMOTE }).shouldBeEmpty()
    }

    "an HTTPS_PROXY the agent can't use should be ignored with a warning that doesn't quote it" {
      val env = mapOf("HTTPS_PROXY" to "socks5://agent:$SECRET@corp:1080")
      val warnings =
        captureLogs<HttpConnectProxy> { select(env = env).shouldBeEmpty() }.filter { it.level == Level.WARN }

      warnings.single().formattedMessage.also {
        it shouldContain "HTTPS_PROXY"
        it shouldContain "directly"
        it shouldNotContain SECRET
      }
      // No endpoint would have used it
      captureLogs<HttpConnectProxy> { select([HostPort("localhost", PROXY_AGENT_PORT)], env = env) }.shouldBeEmpty()
    }

    "the JVM's settings should cover an endpoint with https.proxyHost set, or a ProxySelector that names a proxy" {
      withSystemProperty("https.proxyHost", "corp", OverrideMode.SetOrOverride) {
        HttpConnectProxy.jvmRoutes(REMOTE) shouldBe true
      }

      // gRPC asks a selector about the first, and the agent itself about the second, which no URI has as its host
      [REMOTE, UNDERSCORED].forEach { endpoint ->
        withProxySelector(ProxySelector.of(InetSocketAddress.createUnresolved("corp", 3128))) {
          HttpConnectProxy.jvmRoutes(endpoint) shouldBe true
        }
        withProxySelector(ProxySelector.of(null)) { HttpConnectProxy.jvmRoutes(endpoint) shouldBe false }
        withProxySelector(null) { HttpConnectProxy.jvmRoutes(endpoint) shouldBe false }
      }
    }

    "the JVM's HTTP proxy for a name gRPC refuses should be its selector's first, with its authenticator's login" {
      fun dialed(endpoint: HostPort) = HttpConnectProxy.ofJvm(endpoint)?.addressesFor(endpoint) { [UP] }?.single()

      withSystemProperties(
        mapOf("https.proxyHost" to "corp", "https.proxyPort" to "3128", "http.nonProxyHosts" to "in_*"),
        OverrideMode.SetOrOverride,
      ) {
        dialed(UNDERSCORED).shouldNotBeNull().apply {
          proxyAddress shouldBe InetSocketAddress(UP, 3128)
          targetAddress shouldBe InetSocketAddress.createUnresolved("prom_proxy", PROXY_AGENT_PORT)
          username.shouldBeNull()
        }
        HttpConnectProxy.ofJvm(HostPort("in_house", PROXY_AGENT_PORT)).shouldBeNull()

        val before = Authenticator.getDefault()
        // As an app's does, it gives the login only to a proxy, and knows it by its URL
        Authenticator.setDefault(
          object : Authenticator() {
            override fun getPasswordAuthentication() =
              if (requestorType == RequestorType.PROXY)
                PasswordAuthentication("$requestingHost at $requestingURL", SECRET.toCharArray())
              else
                null
          },
        )
        try {
          dialed(UNDERSCORED).shouldNotBeNull().let { it.username to it.password } shouldBe
            ("corp at https://corp:3128" to SECRET)
        } finally {
          Authenticator.setDefault(before)
        }
      }
      withProxySelector(ProxySelector.of(null)) { HttpConnectProxy.ofJvm(UNDERSCORED).shouldBeNull() }
      // As an app's may, since such a URI has no host
      val throwing = mockk<ProxySelector> { every { select(any()) } throws IllegalArgumentException("no host") }
      withProxySelector(throwing) { HttpConnectProxy.ofJvm(UNDERSCORED).shouldBeNull() }
    }

    // ==================== The HTTP Proxy's Addresses ====================

    "every address of the HTTP proxy's name should be dialed, in the order the lookup gives them" {
      val addresses = select(setting = "http://u:p@corp:3128").getValue(REMOTE).addressesFor(REMOTE) { [DOWN, UP] }

      addresses.map { it.proxyAddress } shouldBe [InetSocketAddress(DOWN, 3128), InetSocketAddress(UP, 3128)]
      addresses.map { "${it.username}:${it.password}" }.distinct() shouldBe ["u:p"]
    }

    // As with a server's own addresses, and as the Go and Rust agents do
    "a call should go through the HTTP proxy's next address when nothing listens at the first" {
      withServer { endpoint ->
        withConnectProxy { httpProxy, address ->
          withChannel(endpoint, address, { [DOWN, UP] }) { _, call -> call().status.code shouldBe Code.UNIMPLEMENTED }
          httpProxy.tunnels shouldBe [endpoint.spec]
        }
      }
    }

    // A channel is kept between an agent's attempts when it has one endpoint
    "an HTTP proxy's name should be looked up again at the next attempt, and the first failure name it" {
      val lookups = AtomicInteger()
      withServer { endpoint ->
        withConnectProxy { _, address ->
          val lookUp = { name: String ->
            if (lookups.incrementAndGet() == 1) throw UnknownHostException("$name: no address") else arrayOf(UP)
          }
          withChannel(endpoint, address, lookUp) { channel, call ->
            call().also {
              it.status.code shouldBe Code.UNAVAILABLE
              it.rootCause.shouldBeInstanceOf<UnknownHostException>().message shouldContain LOOPBACK_HOST
            }
            // A call made before the lookup has ended gets the last failure, so this tries again, as the agent does
            eventually(CALL_SECS.seconds) {
              channel.resetConnectBackoff()
              call().status.code shouldBe Code.UNIMPLEMENTED
            }
          }
        }
      }
    }

    // A lookup can take minutes, and an agent's stop shuts the channel down
    "a channel shut down as the HTTP proxy's name is looked up should end the call at once" {
      val lookingUp = CompletableDeferred<Unit>()
      val release = CountDownLatch(1)
      val lookUp = { _: String ->
        lookingUp.complete(Unit)
        release.await()
        arrayOf(UP)
      }
      try {
        withChannel(REMOTE, "corp:3128", lookUp) { channel, call ->
          coroutineScope {
            val failure = async { call() }
            lookingUp.await()
            channel.shutdownNow()
            failure.await().status.description.orEmpty() shouldContain "shutdown"
          }
        }
      } finally {
        release.countDown()
      }
    }

    "an IPv6 endpoint should be asked for in brackets" {
      withConnectProxy(login = "agent:$SECRET") { httpProxy, address ->
        withChannel(HostPort("fd00::1", PROXY_AGENT_PORT), address, { [UP] }) { _, call ->
          call().rootCause.message shouldContain "407"
        }
        httpProxy.refused.distinct() shouldBe ["[fd00::1]:$PROXY_AGENT_PORT"]
      }
    }

    // ==================== The Options ====================

    "the options should resolve agent.proxy.httpProxy for every endpoint and log it without its login" {
      val events =
        captureLogs("io.prometheus.agent") {
          val options =
            agentOptions(
              ["--proxy", "a.example.com,b.example.com:443", "-Dagent.proxy.httpProxy=http://u:$SECRET@corp:3128"],
              exitOnMissingConfig = false,
            )
          options.httpProxies.keys shouldBe
            setOf(HostPort("a.example.com", PROXY_AGENT_PORT), HostPort("b.example.com", 443))
          options.httpProxyDesc shouldBe "corp:3128 (agent.proxy.httpProxy)"
        }.map { it.formattedMessage }

      events.single { it.startsWith("httpProxy:") } shouldBe "httpProxy: corp:3128 (agent.proxy.httpProxy)"
      events.forEach { it shouldNotContain SECRET }
      agentOptions(["--proxy", "a.example.com"], exitOnMissingConfig = false).httpProxyDesc.shouldBeNull()
    }

    "a bad agent.proxy.httpProxy should fail the agent's startup" {
      shouldBeRejected {
        agentOptions(["-Dagent.proxy.httpProxy=https://u:$SECRET@corp:3128"], exitOnMissingConfig = false)
      }.message.orEmpty().also {
        it shouldContain "agent.proxy.httpProxy"
        it shouldNotContain SECRET
      }
    }

    "an embedded agent's settings should show the proxy without its login" {
      ["http://u:$SECRET@corp:3128", "u:$SECRET@corp:3128"].forEach { url ->
        val shown = "${embeddedAgent { setting("proxy.httpProxy", url) }}"
        shown shouldContain "httpProxy=***@corp:3128"
        shown shouldNotContain SECRET
      }
      "${embeddedAgent { setting("proxy.httpProxy", HTTP_PROXY_URL) }}" shouldContain "httpProxy=$HTTP_PROXY_URL"
    }

    // With no host, the password stands where the host or the port does, and the agent refuses the setting.
    "an embedded agent's settings should show only that a proxy the agent can't read is set" {
      assertSoftly {
        for (url in [
          "http://agent:$SECRET",
          "agent:$SECRET",
          "http://agent:$SECRET:x",
          "http://agent:$SECRET/x",
          "http://corp:3128@agent:$SECRET",
        ]) {
          withClue(url) {
            val shown = "${embeddedAgent { setting("proxy.httpProxy", url) }}"
            shown shouldContain "httpProxy=(set)"
            shown shouldNotContain SECRET
          }
        }
      }
    }
  }

  companion object {
    private const val HTTP_PROXY_URL = "http://corp:3128"
    private const val SECRET = "hunter2"
    private val REMOTE = HostPort("proxy.example.com", PROXY_AGENT_PORT)
    private val UNDERSCORED = HostPort("prom_proxy", PROXY_AGENT_PORT)

    // withConnectProxy listens on 127.0.0.1 alone, so its port at the IPv6 loopback address refuses a connection
    private val DOWN = InetAddress.getByName("::1")
    private val UP = InetAddress.getByName(LOOPBACK_HOST)
    private const val CALL_SECS = 10L
  }
}
