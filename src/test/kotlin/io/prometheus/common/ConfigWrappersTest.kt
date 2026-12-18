@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import com.pambrose.common.service.MetricsConfig
import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeEmpty
import io.prometheus.common.TestPorts.AGENT_ADMIN_PORT
import io.prometheus.common.TestPorts.AGENT_METRICS_PORT
import io.prometheus.common.TestPorts.PROXY_ADMIN_PORT
import io.prometheus.common.TestPorts.PROXY_METRICS_PORT

class ConfigWrappersTest : StringSpec() {
  private fun loadDefaultConfigVals(): ConfigVals {
    val config = ConfigFactory.load()
    return ConfigVals(config)
  }

  init {
    // ==================== Proxy AdminConfig Tests ====================

    "newAdminConfig for proxy should create config with correct values" {
      val configVals = loadDefaultConfigVals()
      val adminConfig = ConfigWrappers.newAdminConfig(
        enabled = true,
        port = 8099,
        host = "127.0.0.1",
        admin = configVals.proxy.admin,
      )

      adminConfig.enabled shouldBe true
      adminConfig.port shouldBe 8099
      adminConfig.host shouldBe "127.0.0.1"
      adminConfig.pingPath.shouldNotBeEmpty()
      adminConfig.versionPath.shouldNotBeEmpty()
      adminConfig.healthCheckPath.shouldNotBeEmpty()
      adminConfig.threadDumpPath.shouldNotBeEmpty()
    }

    "newAdminConfig for proxy should respect disabled flag" {
      val configVals = loadDefaultConfigVals()
      val adminConfig = ConfigWrappers.newAdminConfig(
        enabled = false,
        port = 8099,
        host = "0.0.0.0",
        admin = configVals.proxy.admin,
      )

      adminConfig.enabled shouldBe false
    }

    // ==================== Agent AdminConfig Tests ====================

    "newAdminConfig for agent should create config with correct values" {
      val configVals = loadDefaultConfigVals()
      val adminConfig = ConfigWrappers.newAdminConfig(
        enabled = true,
        port = 8199,
        host = "127.0.0.2",
        admin = configVals.agent.admin,
      )

      adminConfig.enabled shouldBe true
      adminConfig.port shouldBe 8199
      adminConfig.host shouldBe "127.0.0.2"
      adminConfig.pingPath.shouldNotBeEmpty()
    }

    // ==================== Proxy MetricsConfig Tests ====================

    "newMetricsConfig for proxy should create config with correct values" {
      val configVals = loadDefaultConfigVals()
      val metricsConfig = ConfigWrappers.newMetricsConfig(
        enabled = true,
        port = PROXY_METRICS_PORT,
        host = "127.0.0.3",
        metrics = configVals.proxy.metrics,
      )

      metricsConfig.enabled shouldBe true
      metricsConfig.port shouldBe PROXY_METRICS_PORT
      metricsConfig.host shouldBe "127.0.0.3"
      metricsConfig.path.shouldNotBeEmpty()
    }

    "newMetricsConfig for proxy should respect disabled flag" {
      val configVals = loadDefaultConfigVals()
      val metricsConfig = ConfigWrappers.newMetricsConfig(
        enabled = false,
        port = PROXY_METRICS_PORT,
        host = "0.0.0.0",
        metrics = configVals.proxy.metrics,
      )

      metricsConfig.enabled shouldBe false
    }

    // ==================== Agent MetricsConfig Tests ====================

    "newMetricsConfig for agent should create config with correct values" {
      val configVals = loadDefaultConfigVals()
      val metricsConfig = ConfigWrappers.newMetricsConfig(
        enabled = true,
        port = 8182,
        host = "127.0.0.4",
        metrics = configVals.agent.metrics,
      )

      metricsConfig.enabled shouldBe true
      metricsConfig.port shouldBe 8182
      metricsConfig.host shouldBe "127.0.0.4"
    }

    // ==================== Proxy ZipkinConfig Tests ====================

    "newZipkinConfig for proxy should create config with correct values" {
      val configVals = loadDefaultConfigVals()
      val zipkinConfig = ConfigWrappers.newZipkinConfig(configVals.proxy.internal.zipkin)

      zipkinConfig.enabled.shouldBeFalse()
      zipkinConfig.hostname.shouldNotBeEmpty()
      zipkinConfig.port shouldBeGreaterThan 0
    }

    // ==================== Agent ZipkinConfig Tests ====================

    "newZipkinConfig for agent should create config with correct values" {
      val configVals = loadDefaultConfigVals()
      val zipkinConfig = ConfigWrappers.newZipkinConfig(configVals.agent.internal.zipkin)

      zipkinConfig.enabled.shouldBeFalse()
      zipkinConfig.hostname.shouldNotBeEmpty()
    }

    // ==================== Proxy AdminConfig Field Value Tests ====================

    "proxy AdminConfig should have correct default path values" {
      val configVals = loadDefaultConfigVals()
      val adminConfig = ConfigWrappers.newAdminConfig(
        enabled = true,
        port = PROXY_ADMIN_PORT,
        host = "0.0.0.0",
        admin = configVals.proxy.admin,
      )

      adminConfig.pingPath shouldBe "ping"
      adminConfig.versionPath shouldBe "version"
      adminConfig.healthCheckPath shouldBe "healthcheck"
      adminConfig.threadDumpPath shouldBe "threaddump"
    }

    "agent AdminConfig should have correct default path values" {
      val configVals = loadDefaultConfigVals()
      val adminConfig = ConfigWrappers.newAdminConfig(
        enabled = true,
        port = AGENT_ADMIN_PORT,
        host = "0.0.0.0",
        admin = configVals.agent.admin,
      )

      adminConfig.pingPath shouldBe "ping"
      adminConfig.versionPath shouldBe "version"
      adminConfig.healthCheckPath shouldBe "healthcheck"
      adminConfig.threadDumpPath shouldBe "threaddump"
    }

    // ==================== MetricsConfig Export Flag Tests ====================

    // Every flag is false by default, so the default config can't tell one flag from another: each is turned on alone,
    // and only it may read true, so two flags crossed in the wrappers fail.
    "proxy MetricsConfig should read each export flag from its own setting" {
      EXPORT_FLAGS.forEach { flag ->
        val metricsConfig =
          ConfigWrappers.newMetricsConfig(
            enabled = true,
            port = PROXY_METRICS_PORT,
            host = "0.0.0.0",
            metrics = testConfigVals("proxy.metrics.${flag.name} = true").proxy.metrics,
          )

        metricsConfig.exportFlags() shouldBe EXPORT_FLAGS.associate { it.name to (it == flag) }
      }
    }

    "agent MetricsConfig should read each export flag from its own setting" {
      EXPORT_FLAGS.forEach { flag ->
        val metricsConfig =
          ConfigWrappers.newMetricsConfig(
            enabled = true,
            port = AGENT_METRICS_PORT,
            host = "0.0.0.0",
            metrics = testConfigVals("agent.metrics.${flag.name} = true").agent.metrics,
          )

        metricsConfig.exportFlags() shouldBe EXPORT_FLAGS.associate { it.name to (it == flag) }
      }
    }

    "proxy MetricsConfig should have all export flags accessible" {
      val configVals = loadDefaultConfigVals()
      val metricsConfig = ConfigWrappers.newMetricsConfig(
        enabled = true,
        port = PROXY_METRICS_PORT,
        host = "0.0.0.0",
        metrics = configVals.proxy.metrics,
      )

      metricsConfig.path shouldBe "metrics"
      metricsConfig.exportFlags().values shouldNotContain true
    }

    "agent MetricsConfig should have all export flags accessible" {
      val configVals = loadDefaultConfigVals()
      val metricsConfig = ConfigWrappers.newMetricsConfig(
        enabled = true,
        port = AGENT_METRICS_PORT,
        host = "0.0.0.0",
        metrics = configVals.agent.metrics,
      )

      metricsConfig.path shouldBe "metrics"
      metricsConfig.exportFlags().values shouldNotContain true
    }

    // ==================== ZipkinConfig Field Value Tests ====================

    "proxy ZipkinConfig should have correct default field values" {
      val configVals = loadDefaultConfigVals()
      val zipkinConfig = ConfigWrappers.newZipkinConfig(configVals.proxy.internal.zipkin)

      zipkinConfig.enabled.shouldBeFalse()
      zipkinConfig.hostname shouldBe "localhost"
      zipkinConfig.port shouldBeGreaterThan 0
      zipkinConfig.path shouldBe "api/v2/spans"
      zipkinConfig.serviceName shouldBe "prometheus-proxy"
    }

    "agent ZipkinConfig should have correct default field values" {
      val configVals = loadDefaultConfigVals()
      val zipkinConfig = ConfigWrappers.newZipkinConfig(configVals.agent.internal.zipkin)

      zipkinConfig.enabled.shouldBeFalse()
      zipkinConfig.hostname shouldBe "localhost"
      zipkinConfig.port shouldBeGreaterThan 0
      zipkinConfig.path shouldBe "api/v2/spans"
      zipkinConfig.serviceName shouldBe "prometheus-agent"
    }
  }

  private companion object {
    // MetricsConfig's export flags, each named as its setting is.
    val EXPORT_FLAGS =
      [
        MetricsConfig::standardExportsEnabled,
        MetricsConfig::memoryPoolsExportsEnabled,
        MetricsConfig::garbageCollectorExportsEnabled,
        MetricsConfig::threadExportsEnabled,
        MetricsConfig::classLoadingExportsEnabled,
        MetricsConfig::versionInfoExportsEnabled,
        MetricsConfig::bufferPoolExportsEnabled,
        MetricsConfig::compilationExportsEnabled,
        MetricsConfig::nativeMemoryExportsEnabled,
      ]

    // Each export flag's value, by its setting's name.
    fun MetricsConfig.exportFlags(): Map<String, Boolean> = EXPORT_FLAGS.associate { it.name to it.get(this) }
  }
}
