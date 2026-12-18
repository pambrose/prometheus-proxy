@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import com.pambrose.common.service.MetricsConfig
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigParseOptions
import com.typesafe.config.ConfigSyntax
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.prometheus.common.ConfigVals
import io.prometheus.common.ConfigWrappers.newAdminConfig
import io.prometheus.common.ConfigWrappers.newMetricsConfig
import io.prometheus.common.ConfigWrappers.newZipkinConfig

class DataClassTest : StringSpec() {
  private fun configVals(str: String): ConfigVals {
    val config = ConfigFactory.parseString(str, ConfigParseOptions.defaults().setSyntax(ConfigSyntax.CONF))
    return ConfigVals(config.withFallback(ConfigFactory.load().resolve()).resolve())
  }

  // A section's config from [setting], built as AgentOptions and ProxyOptions build it: with the enabled flag, port,
  // and host the config sets, here the parsed ones, so a check of any of them reads what the setting made of it.
  private fun agentAdmin(setting: String) =
    configVals(setting).agent.admin.let { newAdminConfig(it.enabled, it.port, it.host, it) }

  private fun agentMetrics(setting: String) =
    configVals(setting).agent.metrics.let { newMetricsConfig(it.enabled, it.port, it.host, it) }

  private fun proxyAdmin(setting: String) =
    configVals(setting).proxy.admin.let { newAdminConfig(it.enabled, it.port, it.host, it) }

  private fun proxyMetrics(setting: String) =
    configVals(setting).proxy.metrics.let { newMetricsConfig(it.enabled, it.port, it.host, it) }

  // The names of the JVM export flags [config] turns on, so a test can see that a flag sets only its own field.
  private fun exportFlagsOn(config: MetricsConfig): Set<String> =
    mapOf(
      "standardExportsEnabled" to config.standardExportsEnabled,
      "memoryPoolsExportsEnabled" to config.memoryPoolsExportsEnabled,
      "garbageCollectorExportsEnabled" to config.garbageCollectorExportsEnabled,
      "threadExportsEnabled" to config.threadExportsEnabled,
      "classLoadingExportsEnabled" to config.classLoadingExportsEnabled,
      "versionInfoExportsEnabled" to config.versionInfoExportsEnabled,
      "bufferPoolExportsEnabled" to config.bufferPoolExportsEnabled,
      "compilationExportsEnabled" to config.compilationExportsEnabled,
      "nativeMemoryExportsEnabled" to config.nativeMemoryExportsEnabled,
    ).filterValues { it }.keys

  init {
    "agent admin config should parse all fields correctly" {
      agentAdmin("agent.admin.enabled=true")
        .also {
          it.enabled.shouldBeTrue()
        }

      agentAdmin("agent.admin.port=888")
        .also {
          it.enabled.shouldBeFalse()
          it.port shouldBe 888
        }

      agentAdmin("agent.admin.host=127.0.0.4")
        .also {
          it.host shouldBe "127.0.0.4"
        }

      agentAdmin("agent.admin.pingPath=a pingpath val")
        .also {
          it.pingPath shouldBe "a pingpath val"
        }

      agentAdmin("agent.admin.versionPath=a versionpath val")
        .also {
          it.versionPath shouldBe "a versionpath val"
        }

      agentAdmin("agent.admin.healthCheckPath=a healthCheckPath val")
        .also {
          it.healthCheckPath shouldBe "a healthCheckPath val"
        }

      agentAdmin("agent.admin.threadDumpPath=a threadDumpPath val")
        .also {
          it.threadDumpPath shouldBe "a threadDumpPath val"
        }
    }

    "agent metrics config should parse all fields correctly" {
      agentMetrics("agent.metrics.enabled=true")
        .also {
          it.enabled.shouldBeTrue()
        }

      agentMetrics("agent.metrics.port=555")
        .also {
          it.enabled.shouldBeFalse()
          it.port shouldBe 555
        }

      agentMetrics("agent.metrics.host=127.0.0.5")
        .also {
          it.host shouldBe "127.0.0.5"
        }

      agentMetrics("agent.metrics.path=a path val")
        .also {
          it.path shouldBe "a path val"
        }

      agentMetrics("agent.metrics.standardExportsEnabled=true")
        .also {
          it.standardExportsEnabled.shouldBeTrue()
        }

      agentMetrics("agent.metrics.memoryPoolsExportsEnabled=true")
        .also {
          it.memoryPoolsExportsEnabled.shouldBeTrue()
        }

      agentMetrics("agent.metrics.garbageCollectorExportsEnabled=true")
        .also {
          it.garbageCollectorExportsEnabled.shouldBeTrue()
        }

      agentMetrics("agent.metrics.threadExportsEnabled=true")
        .also {
          it.threadExportsEnabled.shouldBeTrue()
        }

      agentMetrics("agent.metrics.classLoadingExportsEnabled=true")
        .also {
          it.classLoadingExportsEnabled.shouldBeTrue()
        }

      agentMetrics("agent.metrics.versionInfoExportsEnabled=true")
        .also {
          it.versionInfoExportsEnabled.shouldBeTrue()
        }

      // October #47: the three flags #314 added were checked only for coming out true, which passes even if one
      // flag's value also reached a sibling's field, so these check that every other export flag stays off.
      agentMetrics("agent.metrics.bufferPoolExportsEnabled=true")
        .also {
          exportFlagsOn(it) shouldBe ["bufferPoolExportsEnabled"]
        }

      agentMetrics("agent.metrics.compilationExportsEnabled=true")
        .also {
          exportFlagsOn(it) shouldBe ["compilationExportsEnabled"]
        }

      agentMetrics("agent.metrics.nativeMemoryExportsEnabled=true")
        .also {
          exportFlagsOn(it) shouldBe ["nativeMemoryExportsEnabled"]
        }
    }

    "zipkin config should parse all fields correctly" {
      newZipkinConfig(configVals("agent.internal.zipkin.enabled=true").agent.internal.zipkin)
        .also {
          it.enabled.shouldBeTrue()
        }

      newZipkinConfig(configVals("agent.internal.zipkin.hostname=testval").agent.internal.zipkin)
        .also {
          it.hostname shouldBe "testval"
        }

      newZipkinConfig(configVals("agent.internal.zipkin.port=999").agent.internal.zipkin)
        .also {
          it.port shouldBe 999
        }

      newZipkinConfig(configVals("agent.internal.zipkin.path=a path val").agent.internal.zipkin)
        .also {
          it.path shouldBe "a path val"
        }

      newZipkinConfig(configVals("agent.internal.zipkin.serviceName=a service name").agent.internal.zipkin)
        .also {
          it.serviceName shouldBe "a service name"
        }
    }

    // ==================== Proxy Admin Config Tests ====================

    "proxy admin config should parse all fields correctly" {
      proxyAdmin("proxy.admin.enabled=true")
        .also {
          it.enabled.shouldBeTrue()
        }

      proxyAdmin("proxy.admin.port=777")
        .also {
          it.enabled.shouldBeFalse()
          it.port shouldBe 777
        }

      proxyAdmin("proxy.admin.host=127.0.0.6")
        .also {
          it.host shouldBe "127.0.0.6"
        }

      proxyAdmin("proxy.admin.pingPath=proxy ping val")
        .also {
          it.pingPath shouldBe "proxy ping val"
        }

      proxyAdmin("proxy.admin.versionPath=proxy version val")
        .also {
          it.versionPath shouldBe "proxy version val"
        }

      proxyAdmin("proxy.admin.healthCheckPath=proxy healthCheck val")
        .also {
          it.healthCheckPath shouldBe "proxy healthCheck val"
        }

      proxyAdmin("proxy.admin.threadDumpPath=proxy threadDump val")
        .also {
          it.threadDumpPath shouldBe "proxy threadDump val"
        }
    }

    // ==================== Proxy Metrics Config Tests ====================

    "proxy metrics config should parse all fields correctly" {
      proxyMetrics("proxy.metrics.enabled=true")
        .also {
          it.enabled.shouldBeTrue()
        }

      proxyMetrics("proxy.metrics.port=666")
        .also {
          it.enabled.shouldBeFalse()
          it.port shouldBe 666
        }

      proxyMetrics("proxy.metrics.host=127.0.0.7")
        .also {
          it.host shouldBe "127.0.0.7"
        }

      proxyMetrics("proxy.metrics.path=proxy path val")
        .also {
          it.path shouldBe "proxy path val"
        }

      proxyMetrics("proxy.metrics.standardExportsEnabled=true")
        .also {
          it.standardExportsEnabled.shouldBeTrue()
        }

      proxyMetrics("proxy.metrics.memoryPoolsExportsEnabled=true")
        .also {
          it.memoryPoolsExportsEnabled.shouldBeTrue()
        }

      proxyMetrics("proxy.metrics.garbageCollectorExportsEnabled=true")
        .also {
          it.garbageCollectorExportsEnabled.shouldBeTrue()
        }

      proxyMetrics("proxy.metrics.threadExportsEnabled=true")
        .also {
          it.threadExportsEnabled.shouldBeTrue()
        }

      proxyMetrics("proxy.metrics.classLoadingExportsEnabled=true")
        .also {
          it.classLoadingExportsEnabled.shouldBeTrue()
        }

      proxyMetrics("proxy.metrics.versionInfoExportsEnabled=true")
        .also {
          it.versionInfoExportsEnabled.shouldBeTrue()
        }

      // October #47: the three flags #314 added were checked only for coming out true, which passes even if one
      // flag's value also reached a sibling's field, so these check that every other export flag stays off.
      proxyMetrics("proxy.metrics.bufferPoolExportsEnabled=true")
        .also {
          exportFlagsOn(it) shouldBe ["bufferPoolExportsEnabled"]
        }

      proxyMetrics("proxy.metrics.compilationExportsEnabled=true")
        .also {
          exportFlagsOn(it) shouldBe ["compilationExportsEnabled"]
        }

      proxyMetrics("proxy.metrics.nativeMemoryExportsEnabled=true")
        .also {
          exportFlagsOn(it) shouldBe ["nativeMemoryExportsEnabled"]
        }
    }

    // ==================== Removed Settings ====================

    // metrics.grpc.metricsEnabled and metrics.grpc.allMetricsReported were removed because nothing read them. A
    // config written before then may still set them, and it must keep loading, with the rest of its metrics settings.
    "a config that still sets the removed metrics.grpc keys should load" {
      val config =
        configVals(
          """
          proxy.metrics { enabled = true, grpc { metricsEnabled = true, allMetricsReported = true } }
          agent.metrics { port = 9999, grpc { metricsEnabled = true, allMetricsReported = true } }
          """.trimIndent(),
        )

      config.proxy.metrics.enabled.shouldBeTrue()
      config.agent.metrics.port shouldBe 9999
    }
  }
}
