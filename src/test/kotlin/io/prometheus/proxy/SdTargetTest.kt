@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class SdTargetTest : StringSpec() {
  init {
    "parse should take host:port as the target, and leave the scheme to the scrape config" {
      SdTarget.parse("proxy.example.com:8080") shouldBe SdTarget("proxy.example.com:8080", null, "")
    }

    // Prometheus takes a target as __address__, which can't contain "/", so a URL is split into what it does take.
    "parse should split a URL into its host and port, its scheme, and its path prefix" {
      SdTarget.parse("http://proxy.example.com:8080/") shouldBe SdTarget("proxy.example.com:8080", "http", "")
      SdTarget.parse("HTTPS://proxy.example.com/prom/") shouldBe SdTarget("proxy.example.com", "https", "/prom")
      SdTarget.parse(" http://[::1]:9090 ") shouldBe SdTarget("[::1]:9090", "http", "")
    }

    "parse should reject a value Prometheus couldn't scrape, naming the setting" {
      [
        "",
        "  ",
        "ftp://proxy:1",
        "http://",
        "http://user:pw@proxy:1",
        "http://proxy:1/#f",
        "proxy/x",
        "proxy:1/x",
      ]
        .forEach { prefix ->
          shouldThrow<IllegalArgumentException> { SdTarget.parse(prefix) }.message shouldContain "sdTargetPrefix"
        }
    }

    // A URL's query and fragment were refused, but a host:port's were not, so "localhost:8080?x" was served verbatim as
    // the target, and the scrape URL Prometheus built from it was broken (November #5). An empty one counts too.
    "parse should reject a host:port with a query or a fragment" {
      ["localhost:8080?x", "localhost:8080#f", "localhost?x", "localhost:8080?", "localhost:8080#"]
        .forEach { prefix ->
          shouldThrow<IllegalArgumentException> { SdTarget.parse(prefix) }.message shouldContain "sdTargetPrefix"
        }
    }
  }
}
