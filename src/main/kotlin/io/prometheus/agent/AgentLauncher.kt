@file:JvmName("AgentLauncher")

package io.prometheus.agent

import io.grpc.internal.PickFirstLoadBalancerProvider.GRPC_PF_USE_HAPPY_EYEBALLS
import io.prometheus.Agent
import io.prometheus.common.exitOnFailure
import io.prometheus.common.routeJulToSlf4j
import io.prometheus.common.Utils.suppressKotlinLoggingStartupMessage
import kotlin.system.exitProcess

// The Main-Class of prometheus-agent.jar. Agent can't be it: its GenericService superclass creates a kotlin-logging
// logger in its static initializer, which runs before Agent.main, and kotlin-logging prints its startup line when the
// first logger is created. Nothing here creates a logger, so the line can be turned off before Agent is loaded.
// It also sends java.util.logging, which gRPC logs through, to Logback, for the standalone process alone, and has gRPC
// dial a name's next address once one has taken 250 ms, and keep the first connection a proxy answers on. gRPC goes on
// by itself from an address that refuses it or never answers, but not from one that takes the connection and then says
// nothing, which held a plaintext agent for the connect's whole deadline, though the next address had a proxy. The
// setting is the JVM's, so an app that embeds the agent sets its own. gRPC reads the environment variable of this name
// before the property, so either one the user has set wins. And it ends the process with a status that says so when the
// agent fails while it runs, for a supervisor to start it again.
internal fun main(args: Array<String>) {
  suppressKotlinLoggingStartupMessage()
  routeJulToSlf4j()
  val _ = System.getProperties().putIfAbsent(GRPC_PF_USE_HAPPY_EYEBALLS, "true")
  Agent.startStandalone(args, exitOnMissingConfig = true) { exitOnFailure(::exitProcess) }
}
