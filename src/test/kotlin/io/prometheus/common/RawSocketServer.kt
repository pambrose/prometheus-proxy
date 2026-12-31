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
) {
  getOutputStream().apply {
    write("GET $target HTTP/1.1\r\nHost: localhost\r\n$headers\r\n".toByteArray(Charsets.ISO_8859_1))
    flush()
  }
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
