@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

// Runs [block] with an HTTP proxy that takes [login], or anyone when it's null, and with its host and port. It listens
// on 127.0.0.1 alone, so an agent told that its name has other addresses too finds nothing at them.
suspend fun <T> withConnectProxy(
  login: String? = null,
  block: suspend (httpProxy: ConnectProxy, address: String) -> T,
): T {
  val httpProxy = ConnectProxy(login)
  return rawServer(httpProxy::serve) { port -> block(httpProxy, "$LOOPBACK_HOST:$port") }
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
      val head = client.getInputStream().bufferedReader().lineSequence().takeWhile { it.isNotEmpty() }.toList()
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
