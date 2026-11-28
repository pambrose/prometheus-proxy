/*
 * Copyright © 2026 Paul Ambrose
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common.dashboard

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.http.HttpHeaders
import io.ktor.server.plugins.origin
import io.ktor.server.request.ApplicationRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify

/**
 * [TrustedProxies]: which reverse proxies' `X-Forwarded-For` a dashboard believes, and the client's address it takes
 * from a request: the rightmost entry that isn't a listed proxy when the peer is one, and the peer otherwise.
 */
class TrustedProxiesTest : StringSpec() {
  private fun trusted(vararg entries: String) = TrustedProxies.parse(SETTING, entries.toList())

  private fun refusal(entry: String): String =
    shouldThrow<IllegalArgumentException> { trusted(entry) }.message.orEmpty()

  init {
    // ==================== Which address is the client's ====================

    "with no proxies listed, the peer should be the client, whatever the header says" {
      TrustedProxies.NONE.clientAddress(PROXY, listOf(CLIENT)) shouldBe PROXY
      trusted().clientAddress(PROXY, listOf(CLIENT)) shouldBe PROXY
    }

    // Otherwise a client could choose its own address, and send a fresh one with every guess.
    "a peer that isn't listed should have its header ignored" {
      trusted(PROXY).clientAddress(OTHER_CLIENT, listOf(CLIENT)) shouldBe OTHER_CLIENT
    }

    // The proxy appends the address it heard from; what's to the left of it is the client's own text.
    "a listed peer's rightmost entry should be the client, not one the client wrote before it" {
      trusted(PROXY).clientAddress(PROXY, listOf("$OTHER_CLIENT, $CLIENT")) shouldBe CLIENT
    }

    "a chain of listed proxies should be skipped, in one header line or several" {
      val chain = trusted(PROXY, "10.1.0.0/16")
      chain.clientAddress(PROXY, listOf("$CLIENT, 10.1.2.3")) shouldBe CLIENT
      chain.clientAddress(PROXY, listOf(CLIENT, "10.1.2.3")) shouldBe CLIENT
      chain.clientAddress(PROXY, listOf("$OTHER_CLIENT,$CLIENT ,10.1.2.3 , 10.1.0.9")) shouldBe CLIENT
    }

    // As when a check from inside the proxies' network comes through them: the farthest hop is the closest to a client.
    "when every entry is a listed proxy, the leftmost should be the client" {
      trusted(PROXY, "10.1.0.0/16").clientAddress(PROXY, listOf("10.1.0.9, 10.1.2.3")) shouldBe "10.1.0.9"
    }

    "a listed peer with no header, or an empty one, should be the client" {
      trusted(PROXY).apply {
        clientAddress(PROXY, emptyList()) shouldBe PROXY
        clientAddress(PROXY, listOf("")) shouldBe PROXY
      }
    }

    // A proxy that wrote what it heard from as an address wrote nothing else, so the header can't be read past it.
    "an entry that isn't an IP address, before the client is found, should leave the peer as the client" {
      trusted(PROXY, "10.1.0.0/16").apply {
        listOf("unknown", "_hidden", "client.example.com", "$CLIENT\r\nforged", "$CLIENT, , 10.1.2.3")
          .forEach { header -> clientAddress(PROXY, listOf(header)) shouldBe PROXY }
        clientAddress(PROXY, listOf("$CLIENT, garbage, 10.1.2.3")) shouldBe PROXY
        // Past the client, the rest is the client's own text, and isn't read.
        clientAddress(PROXY, listOf("garbage, $CLIENT")) shouldBe CLIENT
      }
    }

    // As some load balancers write it, and RFC 7239's form of an IPv6 address; shown canonical, which is safe to log.
    "an entry with a port, or in brackets, should give the address alone, in its canonical form" {
      trusted(PROXY).apply {
        clientAddress(PROXY, listOf("$CLIENT:51000")) shouldBe CLIENT
        clientAddress(PROXY, listOf("[2001:db8::7]:4711")) shouldBe "2001:db8::7"
        clientAddress(PROXY, listOf("[2001:DB8:0:0:0:0:0:7]")) shouldBe "2001:db8::7"
        clientAddress(PROXY, listOf("2001:0db8::0007")) shouldBe "2001:db8::7"
        // An IPv4-mapped IPv6 address is the IPv4 address, so a client has one key in the limit however it's written.
        clientAddress(PROXY, listOf("::ffff:$CLIENT")) shouldBe CLIENT
      }
    }

    // CIO gives an IPv6 peer uncompressed.
    "a peer should match its listing however its address is written" {
      trusted("::1").clientAddress("0:0:0:0:0:0:0:1", listOf(CLIENT)) shouldBe CLIENT
      trusted("2001:db8::/32").clientAddress("2001:db8:1:0:0:0:0:5", listOf(CLIENT)) shouldBe CLIENT
    }

    "a peer that isn't an address should be the client, its header ignored" {
      trusted(PROXY).clientAddress("unknown", listOf(CLIENT)) shouldBe "unknown"
    }

    // ==================== Ranges ====================

    "a range should hold every address under its prefix and none past it" {
      trusted("172.16.0.0/12").apply {
        isTrusted("172.16.0.0") shouldBe true
        isTrusted("172.31.255.255") shouldBe true
        isTrusted("172.32.0.0") shouldBe false
        isTrusted("172.15.255.255") shouldBe false
      }
      trusted("10.1.0.0/16").apply {
        isTrusted("10.1.255.255") shouldBe true
        isTrusted("10.2.0.0") shouldBe false
      }
      trusted("2001:db8::/32").apply {
        isTrusted("2001:db8:ffff::1") shouldBe true
        isTrusted("2001:db9::1") shouldBe false
      }
    }

    "an address alone should hold that address only, and an IPv4 range no IPv6 address" {
      trusted(PROXY).apply {
        isTrusted(PROXY) shouldBe true
        isTrusted("10.0.0.6") shouldBe false
        // An IPv4-mapped IPv6 address is the IPv4 address.
        isTrusted("::ffff:$PROXY") shouldBe true
        isTrusted("2001:db8::1") shouldBe false
      }
      trusted("10.0.0.0/8").isTrusted("::a00:5") shouldBe false
    }

    // ==================== Startup ====================

    "the entries should be kept as listed, for the log and the Settings view" {
      trusted(PROXY, "10.1.0.0/16", "2001:db8::/32").entries shouldBe listOf(PROXY, "10.1.0.0/16", "2001:db8::/32")
      TrustedProxies.NONE.entries shouldBe emptyList()
    }

    "an entry that isn't an IP address or a CIDR range should fail, naming the setting and the entry" {
      listOf("nginx", "", " ", "10.0.0.0/", "10.0.0.0/x", "10.0.0.0/16/8", "/16", "10.0.0.0/-1", "10.0.0.0/+8")
        .forEach { entry ->
          refusal(entry) shouldBe
            "$SETTING entry '$entry' isn't an IP address or a CIDR range, such as 10.0.0.5 or 10.1.0.0/16"
        }
    }

    "a prefix longer than its address should fail" {
      refusal("10.0.0.0/33") shouldBe "$SETTING entry '10.0.0.0/33' has a prefix longer than 32 bits"
      refusal("2001:db8::/129") shouldBe "$SETTING entry '2001:db8::/129' has a prefix longer than 128 bits"
      trusted("10.0.0.5/32", "2001:db8::5/128").isTrusted(PROXY) shouldBe true
    }

    // A typo such as 10.0.0.5/8 would otherwise trust the whole of 10.0.0.0/8.
    "a range with bits set past its prefix should fail, naming the range meant" {
      refusal("10.1.2.3/16") shouldBe
        "$SETTING entry '10.1.2.3/16' has bits set past its prefix; did you mean 10.1.0.0/16?"
      refusal("2001:db8::1/32") shouldBe
        "$SETTING entry '2001:db8::1/32' has bits set past its prefix; did you mean 2001:db8::/32?"
    }

    // Which is Ktor's XForwardedHeaders plugin by another name: every client could choose its own address.
    "a range that holds every address should fail" {
      listOf("0.0.0.0/0", "::/0").forEach { entry ->
        refusal(entry) shouldBe
          "$SETTING entry '$entry' trusts every address, which lets any client choose its own; list the reverse proxies"
      }
    }

    // ==================== A request ====================

    "a request's client should be read from its peer and every X-Forwarded-For line" {
      val request = mockk<ApplicationRequest>()
      every { request.origin.remoteAddress } returns PROXY
      every { request.headers.getAll(HttpHeaders.XForwardedFor) } returns listOf(OTHER_CLIENT, CLIENT)
      trusted(PROXY).clientAddress(request) shouldBe CLIENT
    }

    "with no proxies listed, a request's header should not be read at all" {
      val request = mockk<ApplicationRequest>()
      every { request.origin.remoteAddress } returns PROXY
      TrustedProxies.NONE.clientAddress(request) shouldBe PROXY
      verify(exactly = 0) { request.headers }
    }
  }

  private companion object {
    const val SETTING = "proxy.dashboard.trustedProxies"
    const val PROXY = "10.0.0.5"
    const val CLIENT = "203.0.113.7"
    const val OTHER_CLIENT = "198.51.100.1"
  }
}
