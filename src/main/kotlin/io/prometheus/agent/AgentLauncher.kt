@file:JvmName("AgentLauncher")

package io.prometheus.agent

import io.prometheus.Agent
import io.prometheus.common.routeJulToSlf4j
import io.prometheus.common.Utils.suppressKotlinLoggingStartupMessage

// The Main-Class of prometheus-agent.jar. Agent can't be it: its GenericService superclass creates a kotlin-logging
// logger in its static initializer, which runs before Agent.main, and kotlin-logging prints its startup line when the
// first logger is created. Nothing here creates a logger, so the line can be turned off before Agent is loaded.
// It also sends java.util.logging, which gRPC logs through, to Logback, for the standalone process alone.
internal fun main(args: Array<String>) {
  suppressKotlinLoggingStartupMessage()
  routeJulToSlf4j()
  Agent.main(args)
}
