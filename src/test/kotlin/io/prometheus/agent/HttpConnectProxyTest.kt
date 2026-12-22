@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import ch.qos.logback.classic.Level
import io.grpc.HttpConnectProxiedSocketAddress
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.prometheus.common.Utils.HostPort
import io.prometheus.common.captureLogs
import io.prometheus.common.shouldBeRejected
import io.prometheus.common.agentOptions
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.io.IOException

// Which HTTP proxy the agent reaches each endpoint through, and what gRPC is told to dial. The variables can't be set
// in-process, so byEndpoint takes their lookup; AgentHttpProxyTest runs an agent through one.
class HttpConnectProxyTest : StringSpec() {
  private fun select(
    endpoints: List<HostPort> = [REMOTE],
    setting: String = "",
    env: Map<String, String> = emptyMap(),
    jvmRoutes: (HostPort) -> Boolean = { false },
  ) = HttpConnectProxy.byEndpoint(endpoints, setting, env::get, jvmRoutes)

  private fun dialed(proxy: HttpConnectProxy?) =
    proxy?.proxyFor(TARGET).shouldBeInstanceOf<HttpConnectProxiedSocketAddress>()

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
        address.targetAddress shouldBe TARGET
        address.username shouldBe "agent"
        address.password shouldBe "s@c+ret+:%"
      }
    }

    "a proxy's URL should be read with or without a scheme, a login, a port, or a last slash" {
      assertSoftly {
        for ((url, spec, username) in listOf(
          Triple("http://127.0.0.1:3128", "127.0.0.1:3128", null),
          Triple("HTTP://127.0.0.1:3128/", "127.0.0.1:3128", null),
          Triple(" 127.0.0.1:3128 ", "127.0.0.1:3128", null),
          Triple("http://127.0.0.1", "127.0.0.1:80", null),
          Triple("http://[::1]:3128", "[::1]:3128", null),
          Triple("agent@127.0.0.1:3128", "127.0.0.1:3128", "agent"),
          // An @ or a / left as it is in a password
          Triple("http://agent:p@ss/word@127.0.0.1:3128", "127.0.0.1:3128", "agent"),
        )) {
          withClue(url) {
            val proxy = select(setting = url)[REMOTE]
            "$proxy" shouldBe "$spec (agent.proxy.httpProxy)"
            dialed(proxy).username shouldBe username
          }
        }
      }
      dialed(select(setting = "http://agent:p@ss/word@127.0.0.1:3128")[REMOTE]).password shouldBe "p@ss/word"
      dialed(select(setting = "http://agent@127.0.0.1:3128")[REMOTE]).password shouldBe ""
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
      "${select(env = mapOf("HTTPS_PROXY" to "http://corp:3128"))[REMOTE]}" shouldBe "corp:3128 (HTTPS_PROXY)"
      "${select(env = mapOf("https_proxy" to "http://corp:3128"))[REMOTE]}" shouldBe "corp:3128 (https_proxy)"
      "${select(env = mapOf("https_proxy" to "lower:1", "HTTPS_PROXY" to "upper:2"))[REMOTE]}" shouldBe
        "upper:2 (HTTPS_PROXY)"
    }

    "HTTPS_PROXY should skip this machine and what NO_PROXY covers, endpoint by endpoint" {
      val env = mapOf("HTTPS_PROXY" to "http://corp:3128", "NO_PROXY" to "internal.net")
      val endpoints = [HostPort("localhost", 50051), HostPort("standby.internal.net", 50051), REMOTE]

      select(endpoints, env = env).keys shouldBe setOf(REMOTE)
      select(endpoints, env = env - "NO_PROXY" + ("no_proxy" to "*")).shouldBeEmpty()
    }

    "the setting should win over HTTPS_PROXY, and apply to every endpoint, whatever NO_PROXY says" {
      val endpoints = [HostPort("localhost", 50051), REMOTE]
      val chosen =
        select(
          endpoints,
          setting = "http://chosen:8080",
          env = mapOf("HTTPS_PROXY" to "http://corp:3128", "NO_PROXY" to "*"),
          jvmRoutes = { true },
        )

      chosen.keys shouldBe endpoints.toSet()
      chosen.values.map { "$it" }.distinct() shouldBe ["chosen:8080 (agent.proxy.httpProxy)"]
    }

    "HTTPS_PROXY should leave an endpoint the JVM's own proxy settings cover to them" {
      select(env = mapOf("HTTPS_PROXY" to "http://corp:3128"), jvmRoutes = { it == REMOTE }).shouldBeEmpty()
    }

    // Set for the whole machine, so an agent that connects directly today must not stop starting because of one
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
      captureLogs<HttpConnectProxy> { select([HostPort("localhost", 50051)], env = env) }.shouldBeEmpty()
    }

    "the JVM's settings should cover an endpoint with https.proxyHost set, or a ProxySelector that names a proxy" {
      withSystemProperty("https.proxyHost", null) {
        HttpConnectProxy.jvmRoutes(REMOTE) shouldBe false
      }
      withSystemProperty("https.proxyHost", "corp") {
        HttpConnectProxy.jvmRoutes(REMOTE) shouldBe true
      }

      val before = ProxySelector.getDefault()
      try {
        ProxySelector.setDefault(selectorOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("corp", 3128))))
        HttpConnectProxy.jvmRoutes(REMOTE) shouldBe true
        ProxySelector.setDefault(selectorOf(Proxy.NO_PROXY))
        HttpConnectProxy.jvmRoutes(REMOTE) shouldBe false
        // No URI has such a host, so gRPC asks no selector about it
        HttpConnectProxy.jvmRoutes(HostPort("my_proxy", 50051)) shouldBe false
        ProxySelector.setDefault(null)
        HttpConnectProxy.jvmRoutes(REMOTE) shouldBe false
      } finally {
        ProxySelector.setDefault(before)
      }
    }

    "a proxy whose name doesn't resolve should fail the connect, naming the proxy" {
      shouldThrow<UnknownHostException> {
        select(setting = "http://no-such-proxy.invalid:3128")[REMOTE]?.proxyFor(TARGET)
      }.message shouldContain "no-such-proxy.invalid"
    }

    "an address that isn't a host and port, as an in-process server's, should not be proxied" {
      select(setting = "http://127.0.0.1:3128")[REMOTE]?.proxyFor(object : SocketAddress() {}).shouldBeNull()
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
          options.httpProxies.keys shouldBe setOf(HostPort("a.example.com", 50051), HostPort("b.example.com", 443))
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
      "${embeddedAgent { setting("proxy.httpProxy", "http://corp:3128") }}" shouldContain "httpProxy=http://corp:3128"
    }
  }

  private fun selectorOf(proxy: Proxy) =
    object : ProxySelector() {
      override fun select(uri: URI): List<Proxy> = [proxy]

      override fun connectFailed(
        uri: URI,
        address: SocketAddress,
        e: IOException,
      ) = Unit
    }

  private fun withSystemProperty(
    key: String,
    value: String?,
    block: () -> Unit,
  ) {
    fun set(to: String?) {
      val _ = if (to == null) System.clearProperty(key) else System.setProperty(key, to)
    }
    val before = System.getProperty(key)
    set(value)
    try {
      block()
    } finally {
      set(before)
    }
  }

  companion object {
    private const val HTTP_PROXY_URL = "http://corp:3128"
    private const val SECRET = "hunter2"
    private val REMOTE = HostPort("proxy.example.com", 50051)
    private val TARGET = InetSocketAddress.createUnresolved("proxy.example.com", 50051)
  }
}
