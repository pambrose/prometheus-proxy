package io.prometheus.agent.ktor

import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.config.HoconApplicationConfig
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.every
import io.mockk.mockk
import io.prometheus.agent.EmbeddedAgentInfo
import io.prometheus.metrics.model.registry.PrometheusRegistry
import website.agentHealth
import website.module
import website.moduleWithFailureAlerts
import website.moduleWithFileSettings

// The docs site's Ktor Plugin page shows website/KtorPluginExample.kt and website/application.conf: they do what the
// page says.
class KtorPluginExamplesTest : StringSpec() {
  init {
    "the page's module runs without the agent where PROMETHEUS_PROXY isn't set, and its health says so" {
      testApplication {
        application { module() }

        // The tests' environment has no PROMETHEUS_PROXY
        client.get("/health/agent").bodyAsText() shouldBe "off"
        application.prometheusProxyAgent.shouldBeNull()
      }
    }

    "the page's application.conf starts the agent, with the environment's proxy and the file's name" {
      val proxy = "localhost:${closedPort()}"
      testApplication {
        environment { config = pageConfig("PROMETHEUS_PROXY" to proxy, "PROMETHEUS_AGENT_TOKEN" to "s3cret") }
        application {
          moduleWithFileSettings()
          routing { agentHealth() }
        }

        // The proxy is a port nothing listens on, so the agent keeps trying to connect
        client.get("/health/agent").bodyAsText() shouldBe "connecting"
        application.prometheusProxyAgent.shouldNotBeNull().agentName shouldBe "my-app"
      }
    }

    // December 16 review, #40: the handle outlives an agent that stopped on its own, so "connecting" would last as long
    // as the app runs
    "the page's health says an agent that stopped for good is stopped, not connecting" {
      val proxy = "localhost:${closedPort()}"
      testApplication {
        environment { config = pageConfig("PROMETHEUS_PROXY" to proxy) }
        application {
          moduleWithFileSettings()
          routing { agentHealth() }
        }
        startApplication()

        // Stopped behind the plugin's back, as a JVM Error stops it, so the app keeps the handle
        application.prometheusProxyAgent.shouldNotBeNull().shutdown()

        client.get("/health/agent").bodyAsText() shouldBe "stopped"
      }
    }

    "the page's health names what ended an agent that failed" {
      val failed =
        mockk<EmbeddedAgentInfo> {
          every { isConnected } returns false
          every { isRunning } returns false
          every { failure } returns OutOfMemoryError("Java heap space")
        }
      testApplication {
        application {
          attributes.put(AgentKey, failed)
          routing { agentHealth() }
        }

        client.get("/health/agent").bodyAsText() shouldBe "stopped: java.lang.OutOfMemoryError"
      }
    }

    "the page's application.conf leaves the agent off without PROMETHEUS_PROXY" {
      testApplication {
        environment { config = pageConfig() }
        application { moduleWithFileSettings() }
        startApplication()

        application.prometheusProxyAgent.shouldBeNull()
      }
    }

    // Every key of the page's section, and none the plugin doesn't read, which would have no effect
    "the page's application.conf builds the settings the page describes" {
      val section =
        pageConfig("PROMETHEUS_PROXY" to "proxy.example.com:50051", "PROMETHEUS_AGENT_TOKEN" to "s3cret")
          .config(SECTION)
      val config = PrometheusProxyAgentConfig(section)
      config.registry = PrometheusRegistry()

      val shown = config.builder().build().toString()

      shown shouldContain "endpoints=[proxy.example.com:50051]"
      shown shouldContain "agentToken=(set)"
      shown shouldContain "name=my-app"
      shown shouldContain "sources={my_app_metrics=in-process}"
      config.labels shouldBe mapOf("team" to "web")
      FileSettings(section).unknownKeys().shouldBeEmpty()
    }

    // A proxy the agent can't parse fails its start before it dials anything
    "the page's failure alert tells why an agent that can't start stays off" {
      val alerts = mutableListOf<String>()
      testApplication {
        environment { config = pageConfig("PROMETHEUS_PROXY" to "proxy.example.com:not-a-port") }
        application { moduleWithFailureAlerts { alerts += it } }
        startApplication()

        application.prometheusProxyAgent.shouldBeNull()
      }

      alerts.single() shouldContain "The Prometheus agent could not start: "
      alerts.single() shouldContain "not-a-port"
    }

    "the page's failure alert stays quiet without PROMETHEUS_PROXY, which leaves the agent off on purpose" {
      val alerts = mutableListOf<String>()
      testApplication {
        environment { config = pageConfig() }
        application { moduleWithFailureAlerts { alerts += it } }
        startApplication()
      }

      alerts.shouldBeEmpty()
    }
  }

  private companion object {
    const val SECTION = "prometheus-proxy.agent"

    // The page's application.conf, as Ktor loads it, with env standing in for the environment its ${?…} substitutions
    // read
    fun pageConfig(vararg env: Pair<String, String>) =
      HoconApplicationConfig(
        ConfigFactory
          .parseResources("website/application.conf")
          .withFallback(ConfigFactory.parseMap(env.toMap()))
          .resolve(),
      )
  }
}
