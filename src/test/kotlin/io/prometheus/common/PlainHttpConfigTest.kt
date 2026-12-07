@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import ch.qos.logback.classic.Level
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

// December 4 audit, #18: anyone on a plain HTTP fetch's network path can change any setting, such as the proxy an agent
// connects to, and so where an AGENT_TOKEN from the environment goes. The config still loads; the process warns.
class PlainHttpConfigTest : StringSpec() {
  init {
    "a config read over plain http should log a warning naming its url redacted" {
      servingFile("proxy.conf", "proxy { http.port = 4445 }") { port ->
        val warnings =
          captureLogs<BaseOptions> {
            proxyOptions(["-c", "http://ops:$SECRET@localhost:$port/proxy.conf"]).proxyPort shouldBe 4445
          }.filter { it.level == Level.WARN }.map { it.formattedMessage }

        warnings.single { "over plain HTTP" in it }.apply {
          this shouldContain "localhost:$port/proxy.conf"
          this shouldNotContain SECRET
        }
      }
    }

    "only a config url without TLS should count as plain http" {
      BaseOptions.isPlainHttpUrl("http://config.example/proxy.conf").shouldBeTrue()
      BaseOptions.isPlainHttpUrl("HTTP://config.example/proxy.conf").shouldBeTrue()
      BaseOptions.isPlainHttpUrl("https://config.example/proxy.conf").shouldBeFalse()
      BaseOptions.isPlainHttpUrl("/etc/prometheus-proxy/proxy.conf").shouldBeFalse()
    }
  }

  companion object {
    private const val SECRET = "s3cret-config-pw"
  }
}
