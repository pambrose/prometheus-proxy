@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.common.TestPorts.PROXY_AGENT_PORT
import io.prometheus.common.Utils.HostPort
import io.prometheus.common.Utils.parseEndpointList
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

// What the agent takes for a proxy's address, and what it refuses; UtilsTest has the lists of them.
class ProxyEndpointTest : StringSpec() {
  init {
    // gRPC reads a "/", "?", or "#" as the end of the host: for proxy/ it dialed port 443 with TLS, and 80 without, as
    // the log named proxy/:50051.
    "an address should be refused with what a URL has beyond a host and port, and say what to write" {
      assertSoftly {
        [
          "proxy/", "https://proxy/", "proxy/:1234", "http://proxy:1234/", "proxy:1234/path", "proxy?x", "proxy#x",
          "proxy\\", "grpc://proxy:1234", "http://https://proxy", "dns:///proxy:1234", "a b", "a :1234", "a:b:c",
          "a:1234:1234", "[fe80::xyz]",
        ].forEach { entry ->
          withClue(entry) {
            shouldThrow<IllegalArgumentException> { parseEndpointList("good:1234,$entry", PROXY_AGENT_PORT) }
              .message shouldBe "Proxy endpoint '$entry' $NOT_AN_ENDPOINT"
          }
        }
      }
    }

    "an address should be refused with a host the agent could never dial" {
      assertSoftly {
        [
          "a;1234", "'a':1234", "a%62:1234", "a\$b:1234", "a..b", ".a", "b\u00fccher", "127.1:1234", "10.0.0.256",
          "1.2.3.4.", "[fe80::1%br-ab12]:1234",
        ].forEach { entry ->
          withClue(entry) {
            shouldThrow<IllegalArgumentException> { parseEndpointList("good:1234,$entry", PROXY_AGENT_PORT) }
              .message shouldBe "Proxy endpoint '$entry' $NOT_A_HOST"
          }
        }
      }
    }

    // Each of these connects, if its name resolves
    "an address should be taken with each form of a host the agent can dial" {
      assertSoftly {
        [
          "proxy.example.com", "proxy.example.com.", "PROXY", "2130706433", "127.0.0.1", "xn--bcher-kva.example",
          "prom_proxy", "stack_prom-proxy.1", "proxy.1a", "my-app_proxy_1", "-x",
        ].forEach { host ->
          withClue(host) {
            parseEndpointList("$host,http:// $host:+1234", PROXY_AGENT_PORT) shouldBe
              [HostPort(host, PROXY_AGENT_PORT), HostPort(host, 1234)]
          }
        }
        ["::1", "::1%lo0", "::ffff:127.0.0.1", "127.0.0.1", "localhost"].forEach { host ->
          withClue(host) { parseEndpointList("[$host]:1234", PROXY_AGENT_PORT) shouldBe [HostPort(host, 1234)] }
        }
      }
    }

    // The agent uses it for nothing
    "an address should lose a login" {
      assertSoftly {
        ["bob", "bob:$SECRET", "", ":", "a@b:$SECRET", "bob%40corp", "http://bob:$SECRET", "a;b"].forEach { login ->
          withClue(login) {
            parseEndpointList("$login@proxy:1234,$login@[::1]", PROXY_AGENT_PORT) shouldBe
              [HostPort("proxy", 1234), HostPort("::1", PROXY_AGENT_PORT)]
          }
        }
      }
    }

    "no refusal should show a login" {
      assertSoftly {
        for ((spec, message) in mapOf(
          "bob:$SECRET@proxy/" to "Proxy endpoint '***@proxy/' $NOT_AN_ENDPOINT",
          "http://bob:$SECRET/x@proxy:1234" to "Proxy endpoint 'http://***@proxy:1234' $NOT_AN_ENDPOINT",
          "bob:$SECRET@" to "Proxy endpoint '***@' has no host",
          "bob:$SECRET@proxy:x" to "Invalid port in 'proxy:x': 'x' is not a valid integer",
          "https://proxy/?token=$SECRET" to "Proxy endpoint 'https://proxy/?token=***' $NOT_AN_ENDPOINT",
          "bob:$SECRET@127.1" to "Proxy endpoint '***@127.1' $NOT_A_HOST",
          // A comma in a password splits the entry, and its start looks like a port
          "good:1234,bob:$SECRET,x@proxy:1234" to "Proxy endpoint 2 $NOT_AN_ENDPOINT",
        )) {
          withClue(spec) {
            shouldThrow<IllegalArgumentException> { parseEndpointList(spec, PROXY_AGENT_PORT) }.also {
              it.message shouldBe message
              it.stackTraceToString() shouldNotContain SECRET
            }
          }
        }
      }
    }

    // It goes in the log as the ERROR that ends the start
    "a refusal should escape what would break up or rewrite its log line" {
      assertSoftly {
        mapOf(
          "proxy\nINFO ok:1" to "proxy\\nINFO ok:1",
          "proxy\u001b[2J:abc" to "proxy\\u001b[2J:abc",
          "\u202eyxorp:1234" to "\\u202eyxorp:1234",
        ).forEach { (entry, shown) ->
          shouldThrow<IllegalArgumentException> { parseEndpointList(entry, PROXY_AGENT_PORT) }
            .message shouldBe "Proxy endpoint '$shown' $NOT_AN_ENDPOINT"
        }
      }
    }

    "a setting's addresses should be shown without a login, even one split at a comma" {
      assertSoftly {
        mapOf(
          "proxy-a:443, https://proxy-b" to "proxy-a:443, https://proxy-b",
          "proxy-a,bob@proxy-b:443" to "proxy-a,***@proxy-b:443",
          "http://a:$SECRET@proxy-a,b:$SECRET@proxy-b" to "http://***@proxy-a,***@proxy-b",
          "bob:$SECRET,x@proxy" to "***,***@proxy",
          "proxy-a,bob:$SECRET,$SECRET,x@proxy-b,proxy-c" to "proxy-a,***,***,***@proxy-b,proxy-c",
          "https://bob@proxy/?token=$SECRET" to "https://***@proxy/?token=***",
          "https://proxy/?token=a@$SECRET" to "https://***",
          "" to "",
        ).forEach { (spec, shown) -> withClue(spec) { shownEndpoints(spec) shouldBe shown } }
      }
    }

    "a text that quotes an address should lose its login, and nothing else" {
      assertSoftly {
        mapOf(
          "from proxy-a:1 to bob@proxy-b:1" to "from proxy-a:1 to ***@proxy-b:1",
          "bob@proxy/10.0.0.1:1: Connection refused" to "***@proxy/10.0.0.1:1: Connection refused",
          "a:1, [bob:$SECRET@b:1]:50051, [::1]:1" to "a:1, [***@b:1]:50051, [::1]:1",
          "to [bob:a $SECRET@b:1]:50051" to "to [***@b:1]:50051",
          "[bob:$SECRET]$SECRET@b:1]:50051" to "***@b:1]:50051",
          "[bob@corp:]$SECRET@b:1]:50051" to "[***@***@b:1]:50051",
          "no login here" to "no login here",
        ).forEach { (text, shown) -> withClue(text) { withoutEndpointLogins(text) shouldBe shown } }
      }
    }

    // A hostile agent can send the proxy a mebibyte of it. Quadratic, each of these takes minutes.
    "a text should lose its logins in time linear in its length" {
      val length = 1024 * 1024
      val took =
        measureTime {
          ["[", "[ ", "@", "[@", "@ ", "a", "a ", "[a@ ", "]@"].forEach { part ->
            withoutEndpointLogins(part.repeat(length / part.length) + " @")
          }
        }
      took shouldBeLessThan 20.seconds
    }
  }

  companion object {
    private const val SECRET = "hunter2"
  }
}
