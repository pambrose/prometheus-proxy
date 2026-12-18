@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common.dashboard

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.prometheus.common.dashboard.DashboardServer.Companion.batched
import io.prometheus.common.dashboard.DashboardServer.Companion.cookieName
import io.prometheus.common.dashboard.DashboardServer.Companion.hostAllowlist
import io.prometheus.common.dashboard.DashboardServer.Companion.isHostAllowed
import io.prometheus.common.dashboard.DashboardServer.Companion.isOriginAllowed
import io.prometheus.common.dashboard.DashboardServer.Companion.safeNext
import io.prometheus.common.dashboard.DashboardServer.Companion.spaced
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

/**
 * [DashboardServer]'s rules for a request: where a login may send the browser, the session cookie's name, the Origin
 * rule, and the Host allowlist. The same-origin policy does not cover WebSockets, so a page on another site can open
 * one to a dashboard from an operator's browser; the Origin header is what tells the dashboard's own page apart from a
 * foreign one. The live refusals are covered by `ProxyWebDashboardTest` and `ProxyWebDashboardLoginTest`.
 */
class DashboardServerTest : StringSpec() {
  private fun allowed(
    host: String?,
    allowedHosts: List<String>,
    allowedOrigins: List<String> = [],
  ) = isHostAllowed(host, hostAllowlist(allowedHosts, allowedOrigins))

  init {
    // A burst of changes, such as an agent registering two thousand paths as it connects, wakes the push loop at once
    // and then at most once an interval, with the latest, rather than once a change: a push renders and sends every
    // open page. On one thread at a time, conflate's producer hands the first value to the waiting collector before
    // it sends the rest.
    "changes should wake the push loop at once, then at most once an interval, with the latest" {
      val woken =
        withContext(Dispatchers.Default.limitedParallelism(1)) {
          (1..20).asFlow().spaced(200.milliseconds).toList()
        }

      woken shouldBe [1, 20]
    }

    // A targeted change names the pages to push to, so none is dropped: an agent's changes in a burst push to its
    // pages once, with every other agent's that changed in the interval (December 4 audit, #2). In virtual time, so a
    // pause on a busy machine can't move a change across the interval's end, as it could with real delays; and each
    // batch's time is checked, so a batch sent early, or held past the interval, fails.
    "targeted changes should be gathered, the first at once, then every distinct one at most once an interval" {
      runTest {
        val changes =
          flow {
            emit("a")
            delay(50.milliseconds)
            ["b", "a"].forEach { emit(it) }
            delay(50.milliseconds)
            ["c", "b"].forEach { emit(it) }
          }

        val batches = changes.batched(200.milliseconds).map { it to currentTime }.toList()

        batches shouldBe [setOf("a") to 0L, setOf("a", "b", "c") to 200L]
      }
    }

    // Where a successful login goes: the page it was asked for, but only a page of this dashboard, so a link to the
    // login page can't send a browser off-site with a fresh session.
    "safeNext should keep a path under the dashboard's base and send anything else to the base" {
      ["/dashboard", "/dashboard/paths?q=a", "/dashboard/agents/7"].forEach {
        safeNext(it, "/dashboard") shouldBe
        it
      }
      [
        null,
        "",
        "//evil.example",
        "https://evil.example/",
        "/\\evil.example",
        "/other",
        "/dashboardx",
        "/dashboard/../other",
        "dashboard/paths",
        "/dashboard/login",
      ].forEach { safeNext(it, "/dashboard") shouldBe "/dashboard" }
      // Under the base, so each guard, not the base test, refuses them, and a space inside a path, which no page has.
      NOT_PLAIN_PATHS.map { "/dashboard$it" }.forEach { safeNext(it, "/dashboard") shouldBe "/dashboard" }
      safeNext("/dashboard/ /evil.example", "/dashboard") shouldBe "/dashboard"
      // At a root mount every page is under the base, but a protocol-relative URL still isn't a path, nor is any of
      // NOT_PLAIN_PATHS; and a next at the longest the login page carries is kept.
      safeNext("/paths", "") shouldBe "/paths"
      safeNext(LONGEST_NEXT, "") shouldBe LONGEST_NEXT
      (["//evil.example", "/\\evil.example", null] + NOT_PLAIN_PATHS).forEach { safeNext(it, "") shouldBe "/" }
    }

    // A browser decodes %2e in a path before it resolves the dots, so /dashboard/%2e%2e/other lands on /other, outside
    // the base that "/dashboard/../other" above is kept in; in either case, and as one of a segment's two dots alone.
    "safeNext should send a path with a . or .. segment written with %2e to the base" {
      ["/dashboard/%2e%2e/other", "/dashboard/.%2E/other", "/dashboard/%2E./other", "/dashboard/%2e/x"].forEach {
        safeNext(it, "/dashboard") shouldBe "/dashboard"
      }
      ["/%2e%2e/other", "/paths/%2E%2e/x", "/%2e"].forEach { safeNext(it, "") shouldBe "/" }
      // Three dots, or a dot inside a name, written out or as %2e, are a page's segment, not a dot segment.
      ["/dashboard/%2e%2e%2e", "/dashboard/a%2eb", "/dashboard/v1.2"].forEach {
        safeNext(it, "/dashboard") shouldBe it
      }
    }

    // A browser resolves the dots of a path's part before its fragment alone, so /dashboard/..#x lands on /, outside
    // the base: a next is judged by that part, as by the part before its query, and kept whole.
    "safeNext should judge a path by the part before its fragment" {
      ["/dashboard/..#x", "/dashboard/%2e%2e#x", "/dashboard/..#x?y", "/dashboard/login#x"].forEach {
        safeNext(it, "/dashboard") shouldBe "/dashboard"
      }
      ["/..#x", "/a/..#x"].forEach { safeNext(it, "") shouldBe "/" }
      ["/dashboard/paths#top", "/dashboard/paths?q=a#top"].forEach { safeNext(it, "/dashboard") shouldBe it }
      safeNext("/outside#x", "/dashboard", ["/outside"]) shouldBe "/outside#x"
    }

    // The proxy's /screens is outside its dashboard's base, and a login from it must return there, with its query; no
    // other path outside the base, nor one that only starts like the page.
    "safeNext should keep a page the site lists outside its base, and only that page" {
      val outside: Set<String> = ["/outside"]
      safeNext("/outside", "/dashboard", outside) shouldBe "/outside"
      safeNext("/outside?x=1", "/dashboard", outside) shouldBe "/outside?x=1"
      ["/outside/../x", "/outside/x", "/outsider", "/elsewhere", "//outside", "/outside\\x"].forEach {
        safeNext(it, "/dashboard", outside) shouldBe "/dashboard"
      }
      safeNext("/outside", "/dashboard") shouldBe "/dashboard"
      // At a root mount, where every page is under the base anyway.
      safeNext("/outside", "", outside) shouldBe "/outside"
    }

    // A login with no page to return to, as from the login page Log out leaves a browser on, goes where the bare root
    // leads: the site's home, the proxy's /screens while it lists screens, rather than the dashboard the page holds.
    "safeNext should send a login with no page to return to the site's home, where the root leads" {
      val outside: Set<String> = ["/outside"]
      [null, "", "//evil.example", "/elsewhere", "/dashboard/login"].forEach {
        safeNext(it, "/dashboard", outside, home = "/outside") shouldBe "/outside"
      }
      // A page to return to still wins.
      safeNext("/dashboard/paths", "/dashboard", outside, home = "/outside") shouldBe "/dashboard/paths"
      // At a root mount the root is the dashboard, which the root redirect leaves alone, so that's where it goes.
      safeNext(null, "", outside, home = "/outside") shouldBe "/"
    }

    // Cookies are kept per host, not per port, so two proxies on one host, an HA pair, would overwrite each other's.
    "each dashboard port should have its own session cookie" {
      cookieName("proxy", 8094) shouldBe "prometheus_proxy_dashboard_8094"
      cookieName("proxy", 8094) shouldNotBe cookieName("proxy", 8194)
    }

    // A proxy and an agent on one host, each with a dashboard, keep their logins apart, whatever their ports.
    "an agent's dashboard should have a cookie of its own, named for the agent" {
      cookieName("agent", 8095) shouldBe "prometheus_agent_dashboard_8095"
      cookieName("agent", 8094) shouldNotBe cookieName("proxy", 8094)
    }

    "a request with no Origin header should be allowed, since only browsers send one" {
      isOriginAllowed(origin = null, host = "proxy:8094", allowedOrigins = []).shouldBeTrue()
    }

    "an origin naming the dashboard's own host should be allowed" {
      isOriginAllowed("http://proxy:8094", "proxy:8094", []).shouldBeTrue()
      // Hosts are case-insensitive, and a default port is omitted from both headers.
      isOriginAllowed("https://Proxy.Example.com", "proxy.example.com", []).shouldBeTrue()
    }

    "a foreign origin should be refused" {
      isOriginAllowed("https://evil.example.com", "proxy:8094", []).shouldBeFalse()
      // The same host on another port is a different origin.
      isOriginAllowed("http://proxy:9999", "proxy:8094", []).shouldBeFalse()
    }

    "an origin listed in allowedOrigins should be allowed" {
      // Behind a reverse proxy the browser's origin names the public host, not the Host the proxy receives.
      isOriginAllowed("https://dash.example.com", "10.0.0.5:8094", ["https://dash.example.com"]).shouldBeTrue()
      // Case and a trailing slash in the configured entry do not matter.
      isOriginAllowed("https://dash.example.com", "10.0.0.5:8094", ["HTTPS://Dash.Example.com/"]).shouldBeTrue()
      isOriginAllowed("https://other.example.com", "10.0.0.5:8094", ["https://dash.example.com"]).shouldBeFalse()
    }

    "an opaque or malformed origin should be refused" {
      // Sandboxed iframes and file:// pages send the literal "null".
      isOriginAllowed("null", "proxy:8094", []).shouldBeFalse()
      isOriginAllowed("not a url", "proxy:8094", []).shouldBeFalse()
      isOriginAllowed("http://proxy:8094", host = null, allowedOrigins = []).shouldBeFalse()
    }

    // A browser's Origin is a scheme, a host, and a port, no more. The host check read only the authority, so a page of
    // any scheme, or a value with a path, a query, or a login in it, passed whenever its authority matched the Host.
    "an origin that isn't http or https, or carries more than a scheme, a host, and a port, should be refused" {
      [
        "ws://proxy:8094",
        "ftp://proxy:8094",
        "file://proxy:8094",
        "chrome-extension://proxy:8094",
        "http://proxy:8094/",
        "http://proxy:8094/dashboard",
        "http://proxy:8094?x=1",
        "http://proxy:8094#x",
        "http://user@proxy:8094",
        "http:proxy:8094",
      ].forEach { origin ->
        isOriginAllowed(origin, "proxy:8094", []).shouldBeFalse()
      }
    }

    // A dashboard behind a TLS-terminating reverse proxy that passes the browser's Host sees an https Origin and a Host
    // with no port, and one reached directly an http one: the dashboard can't tell which scheme the browser used.
    "an http or https origin naming the dashboard's own host should be allowed without allowedOrigins" {
      isOriginAllowed("https://dash.example.com", "dash.example.com", []).shouldBeTrue()
      isOriginAllowed("http://dash.example.com", "dash.example.com", []).shouldBeTrue()
      isOriginAllowed("HTTPS://DASH.example.com", "dash.example.com", []).shouldBeTrue()
      isOriginAllowed("http://[::1]:8094", "[::1]:8094", []).shouldBeTrue()
    }

    // allowedOrigins listing the https origin was bypassed by the host check, which let in the same host over http, as
    // from a plain-http page on that name, whenever the reverse proxy passed the browser's Host on.
    "an allowedOrigins entry should pin the scheme of the host it names" {
      val https = ["https://dash.example.com"]
      isOriginAllowed("https://dash.example.com", "dash.example.com", https).shouldBeTrue()
      isOriginAllowed("http://dash.example.com", "dash.example.com", https).shouldBeFalse()
      // An entry's default port, written out, names the same origin as a browser's, which never writes it.
      isOriginAllowed("https://dash.example.com", "dash.example.com", ["https://dash.example.com:443"]).shouldBeTrue()
      isOriginAllowed("http://dash.example.com", "dash.example.com", ["https://dash.example.com:443"]).shouldBeFalse()
      // The dashboard's own host, reached by another name, as through a port-forward, keeps the host check.
      isOriginAllowed("http://localhost:8094", "localhost:8094", https).shouldBeTrue()
      // Another port of the listed host is another authority, which the entry doesn't name.
      isOriginAllowed("http://dash.example.com:8094", "dash.example.com:8094", https).shouldBeTrue()
    }

    // ==================== Host allowlist: see DashboardServer.isHostAllowed ====================

    // Opt-in: with no allowedHosts, there is no allowlist and every Host is allowed, even with allowedOrigins set.
    "with no allowedHosts configured every Host should be allowed" {
      hostAllowlist([], ["https://dash.example.com"]).shouldBeNull()
      allowed("evil.example.com", []).shouldBeTrue()
    }

    "with allowedHosts configured an unknown Host name should be refused" {
      allowed("evil.example.com", ["dash.internal"]).shouldBeFalse()
      allowed("evil.example.com:8094", ["dash.internal"]).shouldBeFalse()
    }

    "with allowedHosts configured a listed name should be allowed, ignoring port, case, and a trailing dot" {
      val hosts = ["Dash.Internal", "metrics.example.com:8094"]
      allowed("dash.internal", hosts).shouldBeTrue()
      allowed("DASH.internal.:8094", hosts).shouldBeTrue()
      allowed("metrics.example.com", hosts).shouldBeTrue()
    }

    // A rebound browser sends the attacker's name, never an address, so addresses and localhost stay reachable.
    "with allowedHosts configured IP addresses and localhost should always be allowed" {
      val hosts = ["dash.internal"]
      allowed("10.0.0.5:8094", hosts).shouldBeTrue()
      allowed("[::1]:8094", hosts).shouldBeTrue()
      allowed("localhost:8094", hosts).shouldBeTrue()
    }

    // Behind a reverse proxy that forwards the public Host, that name is already configured as an allowed origin.
    "with allowedHosts configured the hosts of allowedOrigins should be allowed" {
      allowed("dash.example.com", ["dash.internal"], ["https://dash.example.com"]).shouldBeTrue()
    }

    // The Origin check reads an entry's authority raw, so it takes a host name with an underscore, as a browser does,
    // but the allowlist read it with URI.getHost, which gives none for one, so its Host was refused with a 403 though
    // its Origin was allowed (December 16 review, #61).
    "with allowedHosts configured the host of an allowedOrigins entry with an underscore should be allowed" {
      val origins = ["https://dash_proxy.example.com/"]
      isOriginAllowed("https://dash_proxy.example.com", "dash_proxy.example.com", origins).shouldBeTrue()
      hostAllowlist(["dash.internal"], origins) shouldBe ["localhost", "dash.internal", "dash_proxy.example.com"]
      allowed("Dash_Proxy.example.com:443", ["dash.internal"], origins).shouldBeTrue()
    }

    // An entry that isn't an origin, such as the dashboard's own URL, matches no browser's Origin, but its host has
    // always been let in, so a reverse proxy that passes the browser's Host on keeps working; user info isn't a host.
    "with allowedHosts configured an allowedOrigins entry that isn't an origin should still add its host" {
      val entries =
        [
          "https://dash.example.com/dashboard",
          "https://user:secret@dash.example.com",
          "https://dash.example.com?x=1",
          "ftp://dash.example.com:2121",
          "https://dash_proxy.example.com/dashboard",
        ]
      isOriginAllowed("https://dash.example.com", "10.0.0.5:8094", entries).shouldBeFalse()
      hostAllowlist(["dash.internal"], entries) shouldBe
        ["localhost", "dash.internal", "dash.example.com", "dash_proxy.example.com"]
      allowed("dash.example.com", ["dash.internal"], entries).shouldBeTrue()
      allowed("user", ["dash.internal"], entries).shouldBeFalse()
    }

    "an allowedHosts or allowedOrigins entry that does not parse should be ignored" {
      hostAllowlist(["dash.internal", ""], ["not a url"]) shouldBe ["localhost", "dash.internal"]
    }

    // Browsers always send Host, so a request without one is not a rebound browser.
    "with allowedHosts configured a request with no Host header should be allowed" {
      allowed(null, ["dash.internal"]).shouldBeTrue()
    }

    "with allowedHosts configured an empty or malformed Host should be refused" {
      allowed("", ["dash.internal"]).shouldBeFalse()
      allowed("not a host:port:junk", ["dash.internal"]).shouldBeFalse()
    }
  }

  companion object {
    // A path as long as the longest next the login page carries.
    private val LONGEST_NEXT = "/" + "a".repeat(DashboardServer.MAX_NEXT_LENGTH - 1)

    // Nexts a login returns to at no mount. A browser strips a tab or a newline from a URL, and Ktor lets a tab through
    // in Location, so the first two reach it as //evil.example, another site; it trims a leading space; and the last is
    // past the longest the login page carries.
    private val NOT_PLAIN_PATHS = ["/\t/evil.example", "/\n/evil.example", " //evil.example", LONGEST_NEXT + "a"]
  }
}
