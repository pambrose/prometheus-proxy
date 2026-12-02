@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import com.pambrose.common.dsl.KtorDsl
import com.pambrose.common.dsl.blockingGet
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.http.HttpStatusCode
import io.prometheus.common.ConfigVals
import io.prometheus.common.TestPorts.ADMIN_EMPTY_PATH_ADMIN_PORT
import io.prometheus.harness.HarnessConstants.PROXY_PORT
import io.prometheus.harness.support.HarnessSetup
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.withPrefix

class AdminEmptyPathTest : StringSpec() {
  private val proxyConfigVals: ConfigVals.Proxy2 by lazy { proxy.configVals.proxy }

  companion object : HarnessSetup()

  init {
    beforeSpec {
      setupProxyAndAgent(
        proxyPort = PROXY_PORT,
        proxySetup = {
          startProxy(
            adminEnabled = true,
            args = [
              "-Dproxy.admin.port=$ADMIN_EMPTY_PATH_ADMIN_PORT",
              "-Dproxy.admin.pingPath=\"\"",
              "-Dproxy.admin.versionPath=\"\"",
              "-Dproxy.admin.healthCheckPath=\"\"",
              "-Dproxy.admin.threadDumpPath=\"\"",
            ],
          )
        },
        agentSetup = { startAgent(adminEnabled = true) },
      )
    }

    afterSpec {
      takeDownProxyAndAgent()
    }

    "proxy ping path should return not found when empty" {
      proxyConfigVals.admin.apply {
        port shouldBe ADMIN_EMPTY_PATH_ADMIN_PORT
        pingPath shouldBe ""

        KtorDsl.blockingGet("$port/$pingPath".withPrefix()) { response ->
          response.status shouldBe HttpStatusCode.NotFound
        }
      }
    }

    "proxy version path should return not found when empty" {
      proxyConfigVals.admin.apply {
        port shouldBe ADMIN_EMPTY_PATH_ADMIN_PORT
        versionPath shouldBe ""

        KtorDsl.blockingGet("$port/$versionPath".withPrefix()) { response ->
          response.status shouldBe HttpStatusCode.NotFound
        }
      }
    }

    "proxy health check path should return not found when empty" {
      proxyConfigVals.admin.apply {
        healthCheckPath shouldBe ""

        KtorDsl.blockingGet("$port/$healthCheckPath".withPrefix()) { response ->
          response.status shouldBe HttpStatusCode.NotFound
        }
      }
    }

    "proxy thread dump path should return not found when empty" {
      proxyConfigVals.admin.apply {
        threadDumpPath shouldBe ""

        KtorDsl.blockingGet("$port/$threadDumpPath".withPrefix()) { response ->
          response.status shouldBe HttpStatusCode.NotFound
        }
      }
    }
  }
}
