@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.prometheus.common.TestPorts.PROXY_AGENT_PORT
import io.prometheus.common.Utils.HostPort

// NO_PROXY as Go's programs read it, PushProx and vmagent among them, so one value means the same to the agent.
class NoProxyTest : StringSpec() {
  private fun covers(
    list: String,
    host: String,
    port: Int = PROXY_AGENT_PORT,
  ) = NoProxy(list).covers(HostPort(host, port))

  init {
    "localhost and loopback addresses should always be covered" {
      assertSoftly {
        ["localhost", "LOCALHOST", "localhost.", "127.0.0.1", "127.9.9.9", "::1"].forEach { host ->
          withClue(host) { covers("", host) shouldBe true }
        }
        ["proxy.example.com", "10.0.0.5", "localhost.example.com", "fd00::1"].forEach { host ->
          withClue(host) { covers("", host) shouldBe false }
        }
      }
    }

    "a name should cover its host and its subdomains, whatever their case, and nothing else" {
      assertSoftly {
        covers("example.com", "example.com") shouldBe true
        covers("Example.COM", "Proxy.example.com") shouldBe true
        covers("example.com", "proxy.example.com.") shouldBe true
        covers("example.com", "notexample.com") shouldBe false
        covers("example.com", "example.com.evil.net") shouldBe false
      }
    }

    "a name after a dot, or a star and a dot, should cover subdomains alone" {
      assertSoftly {
        [".example.com", "*.example.com"].forEach { entry ->
          withClue(entry) {
            covers(entry, "proxy.example.com") shouldBe true
            covers(entry, "example.com") shouldBe false
          }
        }
      }
    }

    "a star should cover every host" {
      covers("*", "proxy.example.com") shouldBe true
      covers("*", "10.0.0.5") shouldBe true
    }

    "an address or a range should cover the addresses it holds" {
      assertSoftly {
        covers("10.0.0.5", "10.0.0.5") shouldBe true
        covers("10.0.0.5", "10.0.0.50") shouldBe false
        covers("10.0.0.0/8", "10.200.3.4") shouldBe true
        covers("10.0.0.0/8", "11.0.0.1") shouldBe false
        // A range is read by its prefix alone, as Go reads it
        covers("10.1.2.3/8", "10.200.3.4") shouldBe true
        covers("192.168.4.0/22", "192.168.7.255") shouldBe true
        covers("192.168.4.0/22", "192.168.8.0") shouldBe false
        covers("0.0.0.0/0", "8.8.8.8") shouldBe true
        covers("fd00::/8", "fd12::1") shouldBe true
        covers("fd00::/8", "fe80::1") shouldBe false
        covers("FD00::1", "fd00:0::1") shouldBe true
        // Never a name lookup, so a range covers no name, nor a range of one kind an address of the other
        covers("10.0.0.0/8", "proxy.example.com") shouldBe false
        covers("0.0.0.0/0", "fd00::1") shouldBe false
      }
    }

    "an entry with a port should cover that port alone" {
      assertSoftly {
        covers("example.com:$PROXY_AGENT_PORT", "proxy.example.com") shouldBe true
        covers("example.com:443", "proxy.example.com") shouldBe false
        covers("[fd00::1]:$PROXY_AGENT_PORT", "fd00::1") shouldBe true
        covers("[fd00::1]:443", "fd00::1") shouldBe false
      }
    }

    "entries should be separated by commas or spaces, and one that can't be read should cover nothing" {
      assertSoftly {
        covers("a.net, example.com ,b.net", "example.com") shouldBe true
        covers("a.net example.com", "example.com") shouldBe true
        covers(",, ,", "example.com") shouldBe false
        covers("example.com:port,[fd00::1,10.0.0.0/99,10.0.0.0/x,junk/8", "10.0.0.1") shouldBe false
        covers("example.com:port,b.net", "b.net") shouldBe true
      }
    }

    // A value from a file or a YAML block ends in a line break, or has one between its entries
    "a line break should separate entries as a space does" {
      assertSoftly {
        val lists = ["example.com\n", "example.com\r\n", "*\n", "a.net,\nexample.com", "a.net\nexample.com\nb.net"]
        lists.forEach { list ->
          withClue(list) { covers(list, "proxy.example.com") shouldBe true }
        }
        covers("10.0.0.0/8\n", "10.200.3.4") shouldBe true
        covers("example.com:$PROXY_AGENT_PORT\n", "example.com") shouldBe true
        covers("\n", "example.com") shouldBe false
      }
    }
  }
}
