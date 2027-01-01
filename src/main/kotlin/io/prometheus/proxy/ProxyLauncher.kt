@file:JvmName("ProxyLauncher")

package io.prometheus.proxy

import io.prometheus.Proxy
import io.prometheus.common.exitOnFailure
import io.prometheus.common.routeJulToSlf4j
import io.prometheus.common.Utils.suppressKotlinLoggingStartupMessage
import kotlin.system.exitProcess

// The Main-Class of prometheus-proxy.jar. Proxy can't be it: its GenericService superclass creates a kotlin-logging
// logger in its static initializer, which runs before Proxy.main, and kotlin-logging prints its startup line when the
// first logger is created. Nothing here creates a logger, so the line can be turned off before Proxy is loaded.
// It also sends java.util.logging, which gRPC logs through, to Logback, for the standalone process alone, and ends the
// process with a status that says so when the proxy fails while it runs, for a supervisor to start it again.
internal fun main(args: Array<String>) {
  suppressKotlinLoggingStartupMessage()
  routeJulToSlf4j()
  Proxy.startStandalone(args) { exitOnFailure(::exitProcess) }
}
