@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import com.pambrose.common.dsl.GrpcDsl.server
import com.pambrose.common.utils.TlsContext
import com.pambrose.common.utils.TlsContext.Companion.PLAINTEXT_CONTEXT
import com.pambrose.common.utils.TlsUtils.buildClientTlsContext
import com.pambrose.common.utils.TlsUtils.buildServerTlsContext
import io.grpc.LoadBalancer
import io.grpc.LoadBalancerProvider
import io.grpc.LoadBalancerRegistry
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.NameResolver
import io.grpc.NameResolverProvider
import io.grpc.NameResolverRegistry
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status.Code
import io.grpc.StatusException
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.system.OverrideMode
import io.kotest.extensions.system.withSystemProperties
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.prometheus.common.DefaultObjects.EMPTY_INSTANCE
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestCerts.CA_CERT
import io.prometheus.common.TestCerts.SERVER_AUTHORITY
import io.prometheus.common.TestCerts.SERVER_CERT
import io.prometheus.common.TestCerts.SERVER_KEY
import io.prometheus.common.Utils.HostPort
import io.prometheus.common.rootCause
import io.prometheus.common.withConnectProxy
import io.prometheus.grpc.ProxyServiceGrpcKt.ProxyServiceCoroutineImplBase
import io.prometheus.grpc.ProxyServiceGrpcKt.ProxyServiceCoroutineStub
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.net.URLClassLoader
import java.net.UnknownHostException
import java.util.Collections
import java.util.Enumeration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Function
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.seconds

// The channel to a proxy. No name that gRPC refuses resolves here, so each spec of one gives its lookup.
class ProxyChannelTest : StringSpec() {
  // Runs [block] with the port of a server that answers each call as UNIMPLEMENTED, and the authority of each.
  private suspend fun withServer(
    tlsContext: TlsContext = PLAINTEXT_CONTEXT,
    block: suspend (port: Int, authorities: List<String?>) -> Unit,
  ) {
    val authorities = CopyOnWriteArrayList<String?>()
    val recorder =
      object : ServerInterceptor {
        override fun <ReqT : Any, RespT : Any> interceptCall(
          call: ServerCall<ReqT, RespT>,
          requestHeaders: Metadata,
          next: ServerCallHandler<ReqT, RespT>,
        ): ServerCall.Listener<ReqT> {
          authorities += call.authority
          return next.startCall(call, requestHeaders)
        }
      }
    val server =
      server(port = 0, bindAddress = LOOPBACK_HOST, tlsContext = tlsContext) {
        addService(object : ProxyServiceCoroutineImplBase() {})
        intercept(recorder)
      }.start()
    try {
      block(server.port, authorities)
    } finally {
      server.shutdownNow()
    }
  }

  // Runs [block] with a channel to [endpoint], and with a call on it, which gives how it failed: UNIMPLEMENTED once it
  // reached a server.
  private suspend fun withChannel(
    endpoint: HostPort,
    tlsContext: TlsContext = PLAINTEXT_CONTEXT,
    overrideAuthority: String = "",
    lookUp: (String) -> Array<InetAddress> = { [UP] },
    block: suspend (channel: ManagedChannel, call: suspend () -> StatusException) -> Unit,
  ) {
    val channel = lookedUpChannel(endpoint, tlsContext, overrideAuthority, lookUp) {}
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

  // This JVM's class path as an app packed into one JAR can leave it: without gRPC's service files that name its DNS
  // resolver and its pick_first load balancer, where another library's file of the same name was kept
  private class PackedClassPath :
    URLClassLoader(
      System.getProperty("java.class.path").split(File.pathSeparator).map { File(it).toURI().toURL() }.toTypedArray(),
      // The platform's loader is the parent, so gRPC is loaded again, with registries of its own
      ClassLoader.getPlatformClassLoader(),
    ) {
    override fun findResources(name: String): Enumeration<URL> {
      val found = super.findResources(name).toList()
      val kept =
        if (name.startsWith("META-INF/services/io.grpc."))
          found.filterNot { url -> url.readText().let { "DnsNameResolver" in it || "PickFirst" in it } }
        else
          found
      return Collections.enumeration(kept)
    }
  }

  // What the packed [app] gives for a proxy at [port]. Its class path is left open, since its gRPC's threads load
  // classes as they end, a second after its last channel.
  private fun packed(
    app: KClass<out Function<Int, String>>,
    port: Int,
  ): String {
    @Suppress("UNCHECKED_CAST")
    val packedApp =
      PackedClassPath().loadClass(app.java.name).getDeclaredConstructor().newInstance() as Function<Int, String>
    return packedApp.apply(port)
  }

  init {
    "an app packed without the files gRPC finds its providers in should still reach its proxy" {
      withServer { port, _ -> packed(PackedApp::class, port) shouldBe PACKED }
    }

    // Registered in the JVM's registry, the agent's resolver would take over the app's names that have no scheme
    "a packed app's gRPC should keep the resolver and the load balancers the app registered" {
      withServer { port, _ ->
        packed(PackedGrpcApp::class, port) shouldBe "UNIMPLEMENTED, scheme app, dns null, balancer app_policy"
      }
    }

    "an app's gRPC should be left as it is when it has its providers" {
      val resolvers = NameResolverRegistry.getDefaultRegistry()
      val balancers = LoadBalancerRegistry.getDefaultRegistry()
      val before = [providersIn(resolvers), providersIn(balancers)]

      resolvers.getProviderForScheme("dns").shouldNotBeNull()
      balancers.getProvider("pick_first").shouldNotBeNull()
      repeat(3) { proxyChannel(HostPort(LOOPBACK_HOST, 1), PLAINTEXT_CONTEXT, "", "") {}.shutdownNow() }

      [providersIn(resolvers), providersIn(balancers)] shouldBe before
    }

    "each address of the name should be dialed until one answers, and the server told the name" {
      val names = CopyOnWriteArrayList<String>()
      val lookUp = { name: String ->
        names += name
        arrayOf(DOWN, UP)
      }
      withServer { port, authorities ->
        withChannel(HostPort("prom_proxy", port), lookUp = lookUp) { _, call ->
          call().status.code shouldBe Code.UNIMPLEMENTED
        }
        authorities shouldBe ["prom_proxy:$port"]
      }
      names shouldBe ["prom_proxy"]
    }

    // No certificate can be checked for prom_proxy itself
    "TLS should check the proxy's certificate for the name that overrides its own" {
      val serverTls = buildServerTlsContext(SERVER_CERT, SERVER_KEY)
      val clientTls = buildClientTlsContext(trustCertCollectionFilePath = CA_CERT)

      withServer(serverTls) { port, authorities ->
        withChannel(HostPort("prom_proxy", port), clientTls, SERVER_AUTHORITY) { _, call ->
          call().status.code shouldBe Code.UNIMPLEMENTED
        }
        withChannel(HostPort("prom_proxy", port), clientTls, "elsewhere.example.com") { _, call ->
          call().rootCause.message shouldContain "elsewhere.example.com"
        }
        withChannel(HostPort("prom_proxy", port), clientTls) { _, call ->
          call().status.code shouldBe Code.UNAVAILABLE
        }
        authorities shouldBe [SERVER_AUTHORITY]
      }
    }

    "the channel should go through the HTTP proxy the JVM's settings name, which looks the name up" {
      withConnectProxy { httpProxy, address ->
        withSystemProperties(
          mapOf("https.proxyHost" to LOOPBACK_HOST, "https.proxyPort" to address.substringAfterLast(':')),
          OverrideMode.SetOrOverride,
        ) {
          withChannel(HostPort("prom_proxy", 1234)) { _, call ->
            // This HTTP proxy finds no such name, so gives no tunnel
            call().status.code shouldBe Code.UNAVAILABLE
          }
        }
        httpProxy.tunnels.distinct() shouldBe ["prom_proxy:1234"]
      }
    }

    "a name that doesn't resolve should fail the call with why, and be looked up again at the next" {
      val lookups = AtomicInteger()
      val lookUp = { name: String ->
        if (lookups.incrementAndGet() == 1) throw UnknownHostException("$name: no address") else arrayOf(UP)
      }
      withServer { port, _ ->
        withChannel(HostPort("prom_proxy", port), lookUp = lookUp) { channel, call ->
          call().also {
            it.status.code shouldBe Code.UNAVAILABLE
            it.rootCause.shouldBeInstanceOf<UnknownHostException>().message shouldContain "prom_proxy"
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

  companion object {
    // The server listens on 127.0.0.1 alone, so its port at the IPv6 loopback address refuses a connection
    private val DOWN = InetAddress.getByName("::1")
    private val UP = InetAddress.getByName(LOOPBACK_HOST)
    private const val CALL_SECS = 10L
    private const val PACKED = "pick_first null, UNIMPLEMENTED, UNIMPLEMENTED, load balancers 1 more, resolvers 0 more"
  }
}

/**
 * The code of an app, which PackedClassPath loads, gRPC and all, apart from the spec's: it connects to the proxy at a
 * port twice, and gives how each call went, and how many more providers gRPC's registries then hold.
 */
class PackedApp : Function<Int, String> {
  override fun apply(port: Int): String {
    val resolvers = NameResolverRegistry.getDefaultRegistry()
    val balancers = LoadBalancerRegistry.getDefaultRegistry()
    val lost = balancers.getProvider("pick_first")
    val resolversBefore = providersIn(resolvers).size
    val balancersBefore = providersIn(balancers).size
    return [
      "pick_first $lost",
      callThroughChannel(port),
      callThroughChannel(port),
      "load balancers ${providersIn(balancers).size - balancersBefore} more",
      "resolvers ${providersIn(resolvers).size - resolversBefore} more",
    ].joinToString()
  }
}

/** As [PackedApp], in an app that has registered a resolver and a load balancer of its own, and left gRPC's out. */
class PackedGrpcApp : Function<Int, String> {
  override fun apply(port: Int): String {
    val resolvers = NameResolverRegistry.getDefaultRegistry()
    val balancers = LoadBalancerRegistry.getDefaultRegistry()
    resolvers.register(AppResolver())
    balancers.register(AppBalancer())
    return [
      callThroughChannel(port),
      "scheme ${resolvers.defaultScheme}",
      "dns ${resolvers.getProviderForScheme("dns")}",
      "balancer ${balancers.getProvider("app_policy")?.policyName}",
    ].joinToString()
  }

  // Registers what the app's names with no scheme are looked up with, at a lower priority than gRPC's DNS resolver has
  private class AppResolver : NameResolverProvider() {
    override fun isAvailable() = true

    override fun priority() = 4

    override fun getDefaultScheme() = "app"

    override fun newNameResolver(
      targetUri: URI,
      args: NameResolver.Args,
    ): NameResolver? = null
  }

  private class AppBalancer : LoadBalancerProvider() {
    override fun isAvailable() = true

    override fun getPriority() = 5

    override fun getPolicyName() = "app_policy"

    override fun newLoadBalancer(helper: LoadBalancer.Helper): LoadBalancer = error("No channel here asks for it")
  }
}

// Every provider [registry], one of gRPC's, holds. Its own methods give only the one it uses of several alike, so they
// don't show one added for each channel.
private fun providersIn(registry: Any): List<Any?> =
  registry.javaClass.getDeclaredField("allProviders")
    .apply { isAccessible = true }
    .get(registry)
    .let { (it as Collection<*>).toList() }

// How a call through the agent's channel to the proxy at [port] ended, or why there's no channel
private fun callThroughChannel(port: Int): String =
  runCatching {
    val channel = proxyChannel(HostPort("localhost", port), PLAINTEXT_CONTEXT, "", "") {}
    try {
      runBlocking {
        ProxyServiceCoroutineStub(channel).withDeadlineAfter(10, SECONDS).connectAgent(EMPTY_INSTANCE).toString()
      }
    } finally {
      channel.shutdownNow()
    }
  }.getOrElse { if (it is StatusException) it.status.code.name else it.toString() }
