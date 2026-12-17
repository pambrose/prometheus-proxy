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

    // The URI class leaves the host null, and the port -1, for a name it can't parse as a server's, such as one with an
    // underscore, which a Compose service's name often has and Docker's DNS resolves: such a target failed the proxy's
    // startup with service discovery on, as if it weren't host:port.
    "parse should take a host name with an underscore, as a Compose service's may have" {
      SdTarget.parse("prom_proxy:8080") shouldBe SdTarget("prom_proxy:8080", null, "")
      SdTarget.parse("prom_proxy") shouldBe SdTarget("prom_proxy", null, "")
      SdTarget.parse("http://prom_proxy:8080/prom") shouldBe SdTarget("prom_proxy:8080", "http", "/prom")
      SdTarget.parse("https://prom_proxy.example.com/") shouldBe SdTarget("prom_proxy.example.com", "https", "")
    }

    // What the URI class takes as a registry's authority is checked as a host:port is: a host name, and any port in
    // 1-65535, which a server's port must be too.
    "parse should reject a target with no host name, user info, or a port outside 1-65535" {
      [
        ":8080",
        "http://:8080",
        "prom_proxy:x",
        "prom_proxy:+1",
        "prom_proxy:1:2",
        "prom,proxy:8080",
        "user@prom_proxy:8080",
        "http://user@prom_proxy:8080",
        "prom_proxy:0",
        "prom_proxy:65536",
        "proxy:0",
        "http://proxy:65536",
      ]
        .forEach { prefix ->
          shouldThrow<IllegalArgumentException> { SdTarget.parse(prefix) }.message shouldContain "sdTargetPrefix"
        }
    }

    // A host name is labels between dots, each starting and ending with a letter or digit, as the URI class has it,
    // or with '_'; checked for its characters alone, "-", ".", or "a..b" started the proxy, which 4.10.0 refused.
    "parse should reject a host name with an empty label, or a label that starts or ends with '-'" {
      SdTarget.parse("_prom-proxy_:8080") shouldBe SdTarget("_prom-proxy_:8080", null, "")
      SdTarget.parse("http://prom_proxy.example.com.:9090") shouldBe
        SdTarget("prom_proxy.example.com.:9090", "http", "")
      [
        "-:8080",
        ".:8080",
        "..:8080",
        ".prom_proxy:8080",
        "prom_proxy..example.com:8080",
        "-prom_proxy:8080",
        "prom_proxy-:8080",
        "prom_proxy.-example.com",
        "http://-prom_proxy:8080/",
        "https://prom_proxy..example.com/",
      ]
        .forEach { prefix ->
          shouldThrow<IllegalArgumentException> { SdTarget.parse(prefix) }.message shouldContain "sdTargetPrefix"
        }
    }

    // Prometheus percent-encodes __metrics_path__ as it scrapes, so a prefix kept encoded, as /team%20a, was sent
    // encoded twice, as /team%2520a, to a path the URL never named.
    "parse should take a URL's path prefix decoded, which Prometheus encodes as it scrapes" {
      SdTarget.parse("https://gw.example.com/team%20a/") shouldBe SdTarget("gw.example.com", "https", "/team a")
      SdTarget.parse("https://gw.example.com/caf%C3%A9") shouldBe SdTarget("gw.example.com", "https", "/café")
    }

    // Prometheus encodes every character of __metrics_path__ but a '/', so a prefix's %2F, decoded, would be sent as a
    // '/', and the scrape would reach another path than the URL named.
    "parse should reject a URL whose path prefix has an encoded '/', which Prometheus would send as a '/'" {
      ["https://gw.example.com/a%2Fb", "http://gw.example.com/team%2fa/", "http://prom_proxy:8080/%2F"]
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
