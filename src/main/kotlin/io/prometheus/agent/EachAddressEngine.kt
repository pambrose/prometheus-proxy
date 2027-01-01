package io.prometheus.agent

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.CIOEngineConfig
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpStatusCode
import io.ktor.http.hostWithPort
import io.ktor.util.AttributeKey
import io.ktor.utils.io.InternalAPI
import io.prometheus.common.AgentValues.shownMessage
import io.prometheus.common.UrlLogin.withoutLogin
import io.prometheus.common.summary
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.net.ConnectException
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Ktor's CIO engine, which dials only the first address of a target's name, made to go on to the next when one takes no
 * connection, as Prometheus does.
 *
 * It sits beneath the client's retries and redirects, so a scrape is one scrape however many addresses it tried. Only
 * a failed connect goes on: once an address has taken the connection, the target may have the request. Together, the
 * addresses have as long to connect as a name's only one has, so a target that's gone holds the agent, which runs one
 * scrape at a time by default, no longer for having several.
 *
 * CIO asks the engine's `dnsResolver` for a name's addresses, and not at all for a target it reaches through an HTTP
 * proxy, so it's the [resolver] that finds a name has several, and [execute] that then dials them, one call of [cio]
 * for each.
 */
internal class EachAddressEngine private constructor(
  private val cio: HttpClientEngine,
) : HttpClientEngine {
  // By host and port, the address to start with: the one that answered once another's host was gone, until it fails.
  // Only where to start is kept: each scrape looks the name up, so one that moves is followed.
  private val startAt = ConcurrentHashMap<String, String>()

  override val dispatcher get() = cio.dispatcher
  override val config get() = cio.config
  override val supportedCapabilities get() = cio.supportedCapabilities

  // CIO's, whose job the client's requests belong to, so its close waits for them
  override val coroutineContext: CoroutineContext get() = cio.coroutineContext

  @OptIn(InternalAPI::class)
  override suspend fun execute(data: HttpRequestData): HttpResponseData =
    try {
      cio.execute(data, Dialing(address = null), connectTimeout = null)
    } catch (e: SeveralAddresses) {
      dialEach(data, e.addresses)
    }

  // Catches whatever a call throws, its cancellation as its scrape runs out of time included, so that the next scrape
  // doesn't start with the address this one failed at
  @Suppress("TooGenericExceptionCaught")
  private suspend fun dialEach(
    data: HttpRequestData,
    found: List<String>,
  ): HttpResponseData {
    val target = data.url.hostWithPort
    val start = found.indexOf(startAt[target]).coerceAtLeast(0)
    val addresses = found.drop(start) + found.take(start)
    val started = TimeSource.Monotonic.markNow()
    val failures = mutableListOf<Exception>()
    addresses.forEachIndexed { i, address ->
      val left = minOf(-data.attributes[DEADLINE].elapsedNow(), CONNECT_TIMEOUT - started.elapsedNow())
      try {
        return cio.execute(data, Dialing(address), connectTimeout(left, addresses.size - i))
          .also { startNext(target, address, it, failures) }
      } catch (e: Exception) {
        startAt.remove(target, address)
        if (!e.isFailedConnect())
          throw e
        logger.debug {
          "No connection to $target at $address: ${e.summary { shownMessage(withoutLogin(it, "${data.url}")) }}"
        }
        failures += e
      }
    }
    throw failures.first()
  }

  // Has the next scrape of [target] start with [address], which gave [response] after [failures], so that it doesn't
  // wait for a host that's gone again. One that refused the connection is up, and may soon serve the target again, so
  // the next scrape asks it first, as it does once the address's answer is an error.
  private fun startNext(
    target: String,
    address: String,
    response: HttpResponseData,
    failures: List<Exception>,
  ) {
    if (response.statusCode.value >= HttpStatusCode.BadRequest.value)
      startAt.remove(target)
    else if (failures.any { !it.isRefusal() })
      startAt[target] = address
  }

  override fun close() = cio.close()

  // What a call of CIO dials: an [address] of the target's name, or, when null, the name
  private class Dialing(
    val address: String?,
  ) : AbstractCoroutineContextElement(Dialing) {
    companion object Key : CoroutineContext.Key<Dialing>
  }

  // How the resolver has execute dial each of a name's [addresses]. It carries no stack trace, as it's no failure.
  private class SeveralAddresses(
    val addresses: List<String>,
  ) : Exception("The target's name has ${addresses.size} addresses", null, false, false)

  companion object : HttpClientEngineFactory<CIOEngineConfig> {
    private val logger = logger {}

    /** On a request: when its scrape runs out of time, which a name's addresses share. */
    val DEADLINE = AttributeKey<TimeMark>("ScrapeDeadline")

    // How long a connect may take: a name's only address has it all, and the addresses of a name share it
    private val CONNECT_TIMEOUT = 5.seconds

    // The least of a longer time left that an address gets, however many follow it: long enough for a lost SYN to be
    // sent again
    private val MIN_CONNECT_TIMEOUT = 2.seconds

    override fun create(block: CIOEngineConfig.() -> Unit): HttpClientEngine =
      EachAddressEngine(
        CIO.create {
          endpoint.connectTimeout = CONNECT_TIMEOUT.inWholeMilliseconds
          block()
        },
      )

    /** The `dnsResolver` the engine needs, which finds a name's addresses with [lookup]. */
    fun resolver(lookup: suspend (String) -> List<String>): suspend (String) -> List<String> =
      { host ->
        val dialing = currentCoroutineContext()[Dialing]
        val addresses = dialing?.address?.let { listOf(it) } ?: lookup(host).distinct()
        if (dialing != null && addresses.size > 1)
          throw SeveralAddresses(addresses)
        addresses
      }

    /**
     * How long an address may take to connect, with [left] of the time to connect and [addresses] to dial, itself
     * included: its share, but at least [MIN_CONNECT_TIMEOUT], or half of what's left where that's less, so the next
     * has some too. The last has what's left.
     */
    internal fun connectTimeout(
      left: Duration,
      addresses: Int,
    ): Duration = maxOf(left / addresses, minOf(MIN_CONNECT_TIMEOUT, left / 2), 1.milliseconds)

    // Calls the engine with what to dial, and the connect timeout where it isn't CIO's own. The request's timeouts are
    // one object, which a retry of it has too, so a timeout is set each time.
    @OptIn(InternalAPI::class)
    private suspend fun HttpClientEngine.execute(
      data: HttpRequestData,
      dialing: Dialing,
      connectTimeout: Duration?,
    ): HttpResponseData {
      data.getCapabilityOrNull(HttpTimeoutCapability)?.connectTimeoutMillis = connectTimeout?.inWholeMilliseconds
      return withContext(dialing) { execute(data) }
    }

    /**
     * Whether the connect is what failed: refused, out of time (Ktor's exception for that is a ConnectException), or
     * with no way to the address, as when its network is unreachable or its host is down, each a SocketException too.
     * Once a connection is made, the one SocketException it throws is for a reset. A ConnectException's message isn't
     * read, as Ktor's has the target's URL, which may say "reset".
     */
    internal fun Exception.isFailedConnect(): Boolean =
      this is ConnectException || (this is SocketException && "reset" !in message.orEmpty())

    // Whether the address's host refused the connection, as with no program on the port
    private fun Exception.isRefusal(): Boolean = this is ConnectException && this !is ConnectTimeoutException
  }
}
