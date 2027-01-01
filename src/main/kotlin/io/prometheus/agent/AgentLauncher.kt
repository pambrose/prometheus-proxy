@file:JvmName("AgentLauncher")

package io.prometheus.agent

import io.grpc.internal.PickFirstLoadBalancerProvider.GRPC_PF_USE_HAPPY_EYEBALLS
import io.prometheus.Agent
import io.prometheus.common.exitOnFailure
import io.prometheus.common.routeJulToSlf4j
import io.prometheus.common.Utils.suppressKotlinLoggingStartupMessage
import java.io.File
import java.security.Security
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
  val forgetsSoon = forgetAddressesSoon()
  suppressKotlinLoggingStartupMessage()
  routeJulToSlf4j()
  val _ = System.getProperties().putIfAbsent(GRPC_PF_USE_HAPPY_EYEBALLS, "true")
  Agent.startStandalone(args, exitOnMissingConfig = true) {
    agentHttpService.targetAddresses.keepsDotted = forgetsSoon
    exitOnFailure(::exitProcess)
  }
}

// Has the JVM and gRPC, each of which remembers the address a name had for 30 seconds, forget it after 2 on a Docker
// network, and returns whether it asked for that. Docker gives a new container the lowest address that's free, so apps
// redeployed together can trade theirs, and the agent scraped one app as another, with nothing logged, for as long as
// it remembered. Two seconds still cover one scrape's lookups. It's for Docker's own DNS server alone, which answers
// for its containers at once, and it's for their names: TargetAddresses goes on keeping the addresses of targets
// outside Docker. The JVM reads the security property once, at its first lookup, or else a system property of another
// name, and gRPC the system property of the same name, so a time the user has set in any of the three is left as it is.
// A JVM that looks a name up before main, as one with remote JMX on does, keeps its 30 seconds unless that other system
// property is set, and TargetAddresses adds its own 30 to them. An app that embeds the agent sets its own.
internal fun forgetAddressesSoon(resolvConf: File = File("/etc/resolv.conf")): Boolean {
  val isSet =
    Security.getProperty(ADDRESS_TTL) != null ||
      System.getProperty(ADDRESS_TTL) != null ||
      System.getProperty("sun.net.inetaddr.ttl") != null
  val forgetsSoon = !isSet && usesDockerDns(resolvConf)
  if (forgetsSoon) {
    Security.setProperty(ADDRESS_TTL, DOCKER_ADDRESS_TTL_SECS)
    System.setProperty(ADDRESS_TTL, DOCKER_ADDRESS_TTL_SECS)
  }
  return forgetsSoon
}

// Whether names are looked up with the DNS server Docker gives each container on a network made for it, as Compose's
// are. The default bridge network's containers, which can't find one another by name, have the machine's server.
private fun usesDockerDns(resolvConf: File): Boolean =
  runCatching { resolvConf.readLines() }
    .getOrDefault([])
    .any { it.trim().split(WHITESPACE) == ["nameserver", "127.0.0.11"] }

private const val ADDRESS_TTL = "networkaddress.cache.ttl"
private const val DOCKER_ADDRESS_TTL_SECS = "2"
private val WHITESPACE = Regex("\\s+")
