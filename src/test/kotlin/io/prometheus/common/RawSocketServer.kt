@file:Suppress("UndocumentedPublicFunction")

package io.prometheus.common

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread

private const val BACKLOG = 50

// The lines of a request this server was sent, through the blank one that ends its headers
fun Socket.readHead(): List<String> =
  getInputStream().bufferedReader().lineSequence().takeWhile { it.isNotEmpty() }.toList()

// Writes a GET of [target], as it is, with [headers] after its Host header.
fun Socket.sendGet(
  target: String,
  headers: String = "",
) = sendRequest("GET", target, headers)

private fun Socket.sendRequest(
  method: String,
  target: String,
  headers: String,
) {
  getOutputStream().apply {
    write("$method $target HTTP/1.1\r\nHost: localhost\r\n$headers\r\n".toByteArray(Charsets.ISO_8859_1))
    flush()
  }
}

// Sends a [method] of [target] to the loopback [port] as it is, in a raw request line, rather than through a client,
// which would encode it, and returns every byte of the answer: a client shows none of a body a HEAD's answer shouldn't
// have.
fun rawRequest(
  port: Int,
  target: String,
  method: String = "GET",
): String =
  Socket(LOOPBACK_HOST, port).use { socket ->
    socket.soTimeout = 5_000
    // With no length, a POST's body would go on to the connection's close
    socket.sendRequest(method, target, "Connection: close\r\nContent-Length: 0\r\n")
    socket.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
  }

// Runs [respond] with each connection a plain socket server on a loopback port accepts, each on a daemon thread of its
// own, for the length of [block], which is given the port. It then closes the server and every connection it accepted,
// which ends a client still reading one. A server that answers at the byte level sends what no HTTP server would: a
// response that stalls, drips, or is cut short. [respond] leaves its connection open unless it closes it, and anything
// it throws ends only its own connection's thread.
suspend fun <T> rawServer(
  respond: (Socket) -> Unit,
  block: suspend (port: Int) -> T,
): T =
  ServerSocket(0, BACKLOG, InetAddress.getByName(LOOPBACK_HOST)).use { server ->
    val accepted = ConcurrentLinkedQueue<Socket>()
    thread(isDaemon = true) {
      runCatching {
        while (true) {
          val socket = server.accept().also { accepted += it }
          thread(isDaemon = true) { runCatching { respond(socket) } }
        }
      }
    }
    try {
      block(server.localPort)
    } finally {
      accepted.forEach { it.close() }
    }
  }
