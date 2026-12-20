@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.prometheus.common.TestPorts.LOAD_PROXY_METRICS_PORT
import io.kotest.matchers.string.shouldContain
import io.kotest.assertions.throwables.shouldThrow
import io.prometheus.load.support.ProxyProcess

class ProxyProcessTest : StringSpec() {
  init {
    // The start of a `jcmd <pid> Thread.print`, as JDK 25 writes it.
    val dump =
      """
      12345:
      2026-12-16 19:30:00
      Full thread dump OpenJDK 64-Bit Server VM (25.0.5.1+2-LTS mixed mode, sharing):

      "main" #1 [8451] prio=5 os_prio=31 cpu=410.12ms elapsed=60.10s tid=0x0000 nid=8451 waiting on condition
         java.lang.Thread.State: WAITING (parking)
      	at jdk.internal.misc.Unsafe.park(java.base@25.0.5.1/Native Method)

      "grpc-nio-worker-ELG-3-1" #40 daemon prio=5 os_prio=31 cpu=12.00ms elapsed=59.00s tid=0x0000 nid=1 runnable
      "grpc-nio-worker-ELG-3-2" #41 daemon prio=5 os_prio=31 cpu=11.00ms elapsed=59.00s tid=0x0000 nid=2 runnable
      "DefaultDispatcher-worker-1" #50 daemon prio=5 os_prio=31 cpu=1.00ms elapsed=50.00s tid=0x0000 nid=3 waiting
      "DefaultDispatcher-worker-12" #51 daemon prio=5 os_prio=31 cpu=1.00ms elapsed=50.00s tid=0x0000 nid=4 waiting
      "Attach Listener" #60 daemon prio=9 os_prio=31 cpu=0.50ms elapsed=1.00s tid=0x0000 nid=5 waiting on condition
      "G1 Conc#0" os_prio=31 cpu=3.00ms elapsed=60.00s tid=0x0000 nid=6 runnable
      """.trimIndent()

    "a thread dump's threads should be counted by kind, a pool's numbers made #" {
      ProxyProcess.threadGroups(dump) shouldBe
        mapOf(
          "main" to 1,
          "grpc-nio-worker-ELG-#-#" to 2,
          "DefaultDispatcher-worker-#" to 2,
          "Attach Listener" to 1,
          "G# Conc##" to 1,
        )
    }

    "growth should list the kinds that gained threads, the most grown first" {
      val before = mapOf("main" to 1, "DefaultDispatcher-worker-#" to 4, "grpc-nio-worker-ELG-#-#" to 2)
      val after = mapOf("main" to 1, "DefaultDispatcher-worker-#" to 6, "grpc-nio-worker-ELG-#-#" to 12, "fresh" to 1)
      ProxyProcess.threadGrowth(before, after) shouldBe
        listOf("grpc-nio-worker-ELG-#-#" to 10, "DefaultDispatcher-worker-#" to 2, "fresh" to 1)
    }

    "the metrics page should be fetched with only the families asked for, never whole" {
      ProxyProcess.metricsUri(listOf("proxy_agent_map_size", "process_cpu_seconds_total")).toString() shouldBe
        "http://127.0.0.1:$LOAD_PROXY_METRICS_PORT/metrics" +
        "?name%5B%5D=proxy_agent_map_size&name%5B%5D=process_cpu_seconds_total"
      shouldThrow<IllegalArgumentException> { ProxyProcess.metricsUri(listOf()) }.message shouldContain "whole page"
    }

    "a kind that lost threads should not be listed" {
      ProxyProcess.threadGrowth(mapOf("pool-#-thread-#" to 5), mapOf("pool-#-thread-#" to 2)) shouldBe listOf()
    }
  }
}
