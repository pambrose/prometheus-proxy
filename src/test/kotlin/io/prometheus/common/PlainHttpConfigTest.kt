@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import ch.qos.logback.classic.Level
import io.kotest.assertions.assertSoftly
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
    // December 16 review: a config URL's user info now goes as Basic auth, so over plain HTTP its credentials go in the
    // clear, which the warning says, naming the URL masked
    "a config read over plain http with user info should warn, naming its url masked and its credentials in the clear" {
      servingFile("proxy.conf", "proxy { http.port = 4445 }") { port ->
        val warning = plainHttpWarning("http://ops:$SECRET@localhost:$port/proxy.conf")

        assertSoftly {
          warning shouldContain "Reading the config from http://***@localhost:$port/proxy.conf over plain HTTP"
          warning shouldContain "read its credentials, sent in the clear"
          warning shouldNotContain SECRET
          warning shouldNotContain "ops:"
        }
      }
    }

    "a config read over plain http without user info should log a warning that names no credentials" {
      servingFile("proxy.conf", "proxy { http.port = 4445 }") { port ->
        val warning = plainHttpWarning("http://localhost:$port/proxy.conf")

        assertSoftly {
          warning shouldContain "Reading the config from http://localhost:$port/proxy.conf over plain HTTP"
          warning shouldNotContain "credentials"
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

    // The one plain HTTP warning loading the proxy's config from [url] logs, the config loaded
    private fun plainHttpWarning(url: String): String =
      captureLogs<BaseOptions> { proxyOptions(["-c", url]).proxyPort shouldBe 4445 }
        .filter { it.level == Level.WARN }
        .map { it.formattedMessage }
        .single { "over plain HTTP" in it }
  }
}
