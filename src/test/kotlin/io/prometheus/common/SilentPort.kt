@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

private const val CONNECT_MILLIS = 300
private const val MOST_CONNECTIONS = 200

// Runs [block] with a loopback port that never answers a connect, as a host that's gone, or behind a firewall that
// drops what it gets, doesn't. A socket listens on it, and accepts nothing, its backlog filled first: the OS then drops
// each connect, on Linux and macOS alike, where it would refuse one to a port nothing listens on.
suspend fun <T> withSilentPort(block: suspend (port: Int) -> T): T {
  val waiting = mutableListOf<Socket>()
  return ServerSocket(0, 1, InetAddress.getByName(LOOPBACK_HOST)).use { server ->
    try {
      val address = InetSocketAddress(LOOPBACK_HOST, server.localPort)
      while (Socket().also { waiting += it }.connects(address)) {
        check(waiting.size < MOST_CONNECTIONS) { "The OS still answers after $MOST_CONNECTIONS connects" }
      }
      block(server.localPort)
    } finally {
      waiting.forEach { it.close() }
    }
  }
}

private fun Socket.connects(address: InetSocketAddress): Boolean =
  try {
    connect(address, CONNECT_MILLIS)
    true
  } catch (_: SocketTimeoutException) {
    false
  }
