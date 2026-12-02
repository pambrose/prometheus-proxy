package io.prometheus.common

import org.slf4j.bridge.SLF4JBridgeHandler

/**
 * Sends what java.util.logging logs to SLF4J in place of its console handler, so the standalone proxy's and agent's
 * gRPC lines (gRPC logs through java.util.logging) come out through Logback, in its format and at the levels its
 * config sets, where they went to stderr in java.util.logging's own two-line format. Only the fat JARs' launchers
 * call it: an app that embeds the agent sets up its own JVM's java.util.logging. A second call changes nothing.
 */
internal fun routeJulToSlf4j() {
  if (!SLF4JBridgeHandler.isInstalled()) {
    SLF4JBridgeHandler.removeHandlersForRootLogger()
    SLF4JBridgeHandler.install()
  }
}
