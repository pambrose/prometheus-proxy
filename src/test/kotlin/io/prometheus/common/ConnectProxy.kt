@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import java.net.ProxySelector
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

// Runs [block] with a [ConnectProxy] that takes [login], and with its host and port.
suspend fun withConnectProxy(
  login: String? = null,
  block: suspend (httpProxy: ConnectProxy, address: String) -> Unit,
) {
  val httpProxy = ConnectProxy(login)
  rawServer(httpProxy::serve) { port -> block(httpProxy, "$LOOPBACK_HOST:$port") }
}

// Runs [block] with [selector] as the JVM's, whose HTTP proxies gRPC and the agent's HTTP client both take. It's the
// whole JVM's, so this needs the specs to run one at a time, as they do.
inline fun withProxySelector(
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

/**
 * An HTTP proxy that only tunnels, as RFC 9110's CONNECT has it, to whoever sends [login] as Basic auth, or to anyone
 * when it's null.
 */
class ConnectProxy(
  login: String?,
) {
  private val expected =
    login?.let { "Proxy-Authorization: Basic ${Base64.getEncoder().encodeToString(it.toByteArray())}" }

  /** The host and port of each tunnel opened, and of each refused. */
  val tunnels = CopyOnWriteArrayList<String>()
  val refused = CopyOnWriteArrayList<String>()

  fun serve(client: Socket) {
    client.use {
      // Nothing past the head is read here and lost, since the agent waits for the answer before it sends more
      val head = client.readHead()
      val (method, target) = head.first().split(' ')
      check(method == "CONNECT")
      if (expected != null && head.none { it.equals(expected, ignoreCase = true) }) {
        refused += target
        client.answer("407 Proxy Authentication Required", "Proxy-Authenticate: Basic realm=\"corp\"\r\n")
      } else {
        tunnels += target
        Socket(target.substringBeforeLast(':'), target.substringAfterLast(':').toInt()).use { upstream ->
          client.answer("200 Connection established")
          // Either side's close closes the other, or the proxy would wait out its stop's grace for an agent that left
          val _ =
            thread(isDaemon = true) {
              runCatching { upstream.use { client.getInputStream().transferTo(it.getOutputStream()) } }
            }
          upstream.getInputStream().transferTo(client.getOutputStream())
        }
      }
    }
  }

  private fun Socket.answer(
    status: String,
    headers: String = "",
  ) = getOutputStream().write("HTTP/1.1 $status\r\n$headers\r\n".toByteArray())
}
