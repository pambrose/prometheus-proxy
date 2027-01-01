@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.grpc.internal.PickFirstLoadBalancerProvider
import io.grpc.internal.PickFirstLoadBalancerProvider.GRPC_PF_USE_HAPPY_EYEBALLS
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.extensions.system.OverrideMode
import io.kotest.extensions.system.withSystemProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.prometheus.Agent
import io.prometheus.common.routeJulToSlf4j
import java.io.File

// The standalone agent's Main-Class, run here up to Agent.startStandalone, which would run an agent until the JVM
// exits. What it does before a class is loaded, or once its agent fails, only a JVM of its own shows (BaseOptionsTest,
// ExitOnFailureTest).
class AgentLauncherTest : StringSpec() {
  init {
    "the standalone agent should have gRPC try a name's next address while one is slow" {
      withSystemProperty(GRPC_PF_USE_HAPPY_EYEBALLS, null, OverrideMode.SetOrOverride) {
        PickFirstLoadBalancerProvider.isEnabledHappyEyeballs().shouldBeFalse()
        happyEyeballsAtMain().shouldBeTrue()
      }
    }

    "the standalone agent should leave gRPC's setting as the user has it" {
      withSystemProperty(GRPC_PF_USE_HAPPY_EYEBALLS, "false", OverrideMode.SetOrOverride) {
        happyEyeballsAtMain().shouldBeFalse()
      }
    }

    // As Docker writes the file in a container on a network made for it
    "on a Docker network, the JVM and gRPC should forget an address after 2 seconds" {
      addressMemory(DOCKER_RESOLV_CONF) shouldBe "JVM 2, gRPC 2"
      addressMemory("search lan\nnameserver\t127.0.0.11 \n") shouldBe "JVM 2, gRPC 2"
    }

    // There each scrape would wait for an answer from the network
    "with any other DNS server, or none, the JVM and gRPC should keep their 30 seconds" {
      ["nameserver 192.168.65.7", "# nameserver 127.0.0.11", "nameserver 127.0.0.1", "", null].forEach { resolvConf ->
        withClue(resolvConf) { addressMemory(resolvConf) shouldBe "JVM 30, gRPC unset" }
      }
    }

    "a time the user has set for addresses should be kept" {
      val security = File(tempdir(), "java.security").apply { writeText("$ADDRESS_TTL=7\n") }

      addressMemory(DOCKER_RESOLV_CONF, "-Djava.security.properties=$security") shouldBe "JVM 7, gRPC unset"
      addressMemory(DOCKER_RESOLV_CONF, "-Dsun.net.inetaddr.ttl=7") shouldBe "JVM 7, gRPC unset"
      addressMemory(DOCKER_RESOLV_CONF, "-D$ADDRESS_TTL=7") shouldBe "JVM 30, gRPC 7"
    }

    // Where the JVM forgets them all soon, the agent keeps those of targets outside Docker itself (TargetAddressesTest)
    "the standalone agent should see to addresses as it starts" {
      withSystemProperty(GRPC_PF_USE_HAPPY_EYEBALLS, null, OverrideMode.SetOrOverride) {
        mockkStatic(::forgetAddressesSoon) {
          [true, false].forEach { forgetsSoon ->
            every { forgetAddressesSoon(File("/etc/resolv.conf")) } returns forgetsSoon
            val addresses = TargetAddresses { [] }
            val agent = mockk<Agent>(relaxed = true) { every { agentHttpService.targetAddresses } returns addresses }

            atMain { beforeStart -> agent.beforeStart() }
            addresses.keepsDotted shouldBe forgetsSoon
          }
        }
      }
    }
  }

  // How long the JVM and gRPC remember an address once the launcher has read [resolvConf], null for no such file, in a
  // JVM of its own, as each JVM settles it at its first lookup
  private fun addressMemory(
    resolvConf: String?,
    vararg jvmOptions: String,
  ): String {
    val file = File(tempdir(), "resolv.conf")
    resolvConf?.also { file.writeText(it) }
    val java = File(File(System.getProperty("java.home"), "bin"), "java").path
    val process =
      ProcessBuilder(
        java,
        "--add-exports=java.base/sun.net=ALL-UNNAMED",
        *jvmOptions,
        "-cp",
        System.getProperty("java.class.path"),
        AddressMemoryMain::class.java.name,
        file.path,
      ).redirectErrorStream(true).start()
    // The last line, as Java prints one of its own first when JAVA_TOOL_OPTIONS is set
    return process.inputStream.bufferedReader().readLines().lastOrNull().orEmpty()
  }

  // Runs the launcher, and returns whether gRPC has Happy Eyeballs on as it starts the agent.
  private fun happyEyeballsAtMain(): Boolean {
    var isOn: Boolean? = null
    atMain { isOn = PickFirstLoadBalancerProvider.isEnabledHappyEyeballs() }
    return checkNotNull(isOn) { "The launcher didn't start the agent" }
  }

  // Runs the launcher, with [start] in place of the agent's own, given what the launcher has it run on the agent first
  private fun atMain(start: (beforeStart: Agent.() -> Unit) -> Unit) {
    mockkStatic(::routeJulToSlf4j) {
      mockkObject(Agent.Companion) {
        every { routeJulToSlf4j() } returns Unit
        every { Agent.startStandalone(any(), any(), any()) } answers { start(thirdArg()) }
        main(emptyArray())
      }
    }
  }
}

// The main class of AgentLauncherTest's forked JVMs, given the resolv.conf to go by
internal object AddressMemoryMain {
  @JvmStatic
  fun main(args: Array<String>) {
    val forgetsSoon = forgetAddressesSoon(File(args.single()))
    val jvm = Class.forName("sun.net.InetAddressCachePolicy").getMethod("get").invoke(null)
    check(forgetsSoon == (jvm == 2)) { "It says $forgetsSoon" }
    println("JVM $jvm, gRPC ${System.getProperty(ADDRESS_TTL) ?: "unset"}")
  }
}

private const val ADDRESS_TTL = "networkaddress.cache.ttl"

private val DOCKER_RESOLV_CONF =
  """
  # Generated by Docker Engine.
  # This file can be edited; Docker Engine will not make further changes once it
  # has been modified.

  nameserver 127.0.0.11
  options ndots:0

  # Based on host file: '/etc/resolv.conf' (internal resolver)
  # ExtServers: [host(192.168.65.7)]
  """.trimIndent()
