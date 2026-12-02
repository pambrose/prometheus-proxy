@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import com.pambrose.common.dsl.KtorDsl
import com.pambrose.common.dsl.blockingGet
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.prometheus.harness.HarnessConstants.PROXY_PORT
import io.prometheus.harness.support.HarnessSetup
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.withPrefix

class AdminDefaultPathTest : StringSpec() {
  private val agentConfigVals by lazy { agent.agentConfigVals }
  private val proxyConfigVals by lazy { proxy.proxyConfigVals }

  companion object : HarnessSetup()

  init {
    beforeSpec {
      setupProxyAndAgent(
        proxyPort = PROXY_PORT,
        proxySetup = { startProxy(adminEnabled = true) },
        agentSetup = { startAgent(adminEnabled = true) },
      )
    }

    afterSpec {
      takeDownProxyAndAgent()
    }

    "proxy ping path should respond with pong" {
      proxyConfigVals.admin.apply {
        KtorDsl.blockingGet("$port/$pingPath".withPrefix()) { response ->
          response.status shouldBe HttpStatusCode.OK
          response.bodyAsText() shouldStartWith "pong"
        }
      }
    }

    "agent ping path should respond with pong" {
      agentConfigVals.admin.apply {
        KtorDsl.blockingGet("$port/$pingPath".withPrefix()) { response ->
          response.status shouldBe HttpStatusCode.OK
          response.bodyAsText() shouldStartWith "pong"
        }
      }
    }

    "proxy version path should return version info" {
      proxyConfigVals.admin.apply {
        KtorDsl.blockingGet("$port/$versionPath".withPrefix()) { response ->
          response.status shouldBe HttpStatusCode.OK
          response.bodyAsText() shouldContain "version"
        }
      }
    }

    "agent version path should return version info" {
      agentConfigVals.admin.apply {
        KtorDsl.blockingGet("$port/$versionPath".withPrefix()) { response ->
          response.status shouldBe HttpStatusCode.OK
          response.bodyAsText() shouldContain "version"
        }
      }
    }

    "proxy health check path should return health status" {
      proxyConfigVals.admin.apply {
        KtorDsl.blockingGet("$port/$healthCheckPath".withPrefix()) { response ->
          response.status shouldBe HttpStatusCode.OK
          response.bodyAsText().length shouldBeGreaterThan 10
        }
      }
    }

    "agent health check path should return health status" {
      agentConfigVals.admin.apply {
        KtorDsl.blockingGet("$port/$healthCheckPath".withPrefix()) { response ->
          response.status shouldBe HttpStatusCode.OK
          response.bodyAsText().length shouldBeGreaterThan 10
        }
      }
    }

    "proxy thread dump path should return thread dump" {
      proxyConfigVals.admin.apply {
        KtorDsl.blockingGet("$port/$threadDumpPath".withPrefix()) { response ->
          response.status shouldBe HttpStatusCode.OK
          response.bodyAsText().length shouldBeGreaterThan 10
        }
      }
    }

    "agent thread dump path should return thread dump" {
      agentConfigVals.admin.apply {
        KtorDsl.blockingGet("$port/$threadDumpPath".withPrefix()) { response ->
          response.status shouldBe HttpStatusCode.OK
          response.bodyAsText().length shouldBeGreaterThan 10
        }
      }
    }
  }
}
