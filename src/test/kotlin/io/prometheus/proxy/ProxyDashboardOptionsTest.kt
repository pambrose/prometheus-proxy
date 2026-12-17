@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import ch.qos.logback.classic.Level
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain as shouldContainElement
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.prometheus.common.BaseOptions
import io.prometheus.common.BaseOptions.Companion.dashboardUsernameOf
import io.prometheus.common.BaseOptions.Companion.failOnInvalidConfig
import io.prometheus.common.ConfigLoadException
import io.prometheus.common.TestPorts.PROXY_DASHBOARD_PORT
import io.prometheus.common.captureLogs
import io.prometheus.common.isDashboardPath
import io.prometheus.common.proxyOptions
import io.prometheus.common.proxyOptionsFromConfig
import io.prometheus.proxy.dashboard.DashboardFixtures
import io.prometheus.proxy.dashboard.LinkIcon

/**
 * The dashboard's options, `proxy.dashboard` and the `--dashboard*` flags: their defaults, what they refuse while the
 * dashboard is on, and what is logged at startup. Split from [ProxyOptionsTest], which keeps the rest of
 * `ProxyOptions`.
 */
class ProxyDashboardOptionsTest : StringSpec() {
  init {
    // ==================== Enabling, Listening, and Sessions ====================

    // The dashboard must stay OFF unless asked for, matching the admin and metrics posture -- it renders agent
    // names, hostnames, target URLs and recent activity in one place on a port with no TLS, and no auth until a
    // password is set.
    "dashboardEnabled should default to false" {
      val options = proxyOptions([])
      options.dashboardEnabled.shouldBeFalse()
    }

    "default dashboardPort should be $PROXY_DASHBOARD_PORT and be distinct from the admin port" {
      val options = proxyOptions([])
      options.dashboardPort shouldBe PROXY_DASHBOARD_PORT
      // Separate from admin on purpose: k8s probes hit /ping and /healthcheck there, and the dashboard should
      // be firewallable without taking the probe endpoints with it.
      options.dashboardPort shouldNotBe options.adminPort
    }

    "dashboardEnabled and dashboardPort should be settable from the command line" {
      val options = proxyOptions(["--dashboard", "--dashboard_port", "9099", "--dashboard_path", "dashboard"])
      options.dashboardEnabled.shouldBeTrue()
      options.dashboardPort shouldBe 9099
      options.dashboardPath shouldBe "dashboard"
    }

    "an out-of-range dashboardPort should be rejected" {
      shouldThrow<IllegalArgumentException> { proxyOptions(["--dashboard_port", "70000"]) }
    }

    "an empty dashboardPath should be rejected when the dashboard is enabled" {
      val exception =
        shouldThrow<IllegalArgumentException> {
          proxyOptionsFromConfig("""proxy.dashboard.path = "" """, extraArgs = ["--dashboard"])
        }
      exception.message shouldContain "dashboardPath is empty"
    }

    // It goes unescaped into the pages' links, scripts, and style block, and the session cookie's Path (December 4
    // audit, #36).
    "a dashboardPath of anything but URL path characters, or with a dot segment, should be refused" {
      listOf("/", "dashboard", "/ops/dash-board_1.0~x/", "//").forEach { isDashboardPath(it).shouldBeTrue() }
      listOf("""a")}""", "a b", "a;b", "a/../b", "./a", "a//b", "a%2Fb", "a\\b", "caf\u00e9").forEach {
        isDashboardPath(it).shouldBeFalse()
      }
      val exception =
        shouldThrow<IllegalArgumentException> {
          proxyOptionsFromConfig("""proxy.dashboard.path = "a b" """, extraArgs = ["--dashboard"])
        }
      exception.message shouldContain "dashboardPath must be letters, digits"
      exception.message shouldContain ": a b"
      // Only while the dashboard is on, as the empty path's check.
      proxyOptionsFromConfig("""proxy.dashboard.path = "a b" """).dashboardPath shouldBe "a b"
    }

    "dashboardPort of 0 should be rejected" {
      val exception = shouldThrow<IllegalArgumentException> { proxyOptions(["--dashboard_port", "0"]) }
      exception.message shouldContain "dashboardPort"
    }

    "dashboardHost should default to all interfaces and be settable from the command line" {
      proxyOptions([]).dashboardHost shouldBe "0.0.0.0"
      proxyOptions(["--dashboard_host", "127.0.0.1"]).dashboardHost shouldBe "127.0.0.1"
    }

    "a blank dashboardHost should be rejected when the dashboard is enabled" {
      val exception =
        shouldThrow<IllegalArgumentException> {
          proxyOptionsFromConfig("""proxy.dashboard.host = "" """, extraArgs = ["--dashboard"])
        }
      exception.message shouldContain "dashboardHost"
    }

    "a non-positive dashboard maxSessions should be rejected when the dashboard is enabled" {
      val exception =
        shouldThrow<IllegalArgumentException> { proxyOptions(["--dashboard", "-Dproxy.dashboard.maxSessions=0"]) }
      exception.message shouldContain "maxSessions"
    }

    "the dashboard's maxSessions should be logged at startup when the dashboard is enabled" {
      captureLogs<ProxyOptions>(Level.INFO) { proxyOptions(["--dashboard"]) }
        .map { it.formattedMessage } shouldContainElement "dashboard.maxSessions: 50"
    }

    // Without a login the dashboard has no authentication, so listening on every interface earns a startup warning.
    // Only a literal wildcard address counts: a hostname is never resolved at startup just to decide whether to warn.
    "only a wildcard address counts as listening on all interfaces" {
      BaseOptions.isWildcardAddress("0.0.0.0").shouldBeTrue()
      BaseOptions.isWildcardAddress("::").shouldBeTrue()
      BaseOptions.isWildcardAddress("[::]").shouldBeTrue()
      BaseOptions.isWildcardAddress("127.0.0.1").shouldBeFalse()
      BaseOptions.isWildcardAddress("::1").shouldBeFalse()
      BaseOptions.isWildcardAddress("dashboard.internal").shouldBeFalse()
    }

    // ==================== Allowed Hosts ====================

    // December 4 audit, #33: a page whose DNS name rebinds to the dashboard's address sends that name as its Host, so
    // an open dashboard answers, with none listed, only to this machine's own names (and IP addresses, which the server
    // always allows). A login keeps the old default, any name, since a rebound page can't give it.
    "with no login and none listed, the dashboard should answer to localhost, this machine, and its listen name" {
      BaseOptions.allowedHostsOf(
        configured = [],
        hasLogin = false,
        listenHost = "Dash.Internal.",
        machineName = { "build-07" },
      ) shouldBe ["localhost", "build-07", "dash.internal"]
    }

    "an address, a failed lookup, or a repeat should add no name to the default" {
      for (listenHost in ["0.0.0.0", "::", "[::]", "127.0.0.1", "localhost"]) {
        BaseOptions.allowedHostsOf(
          configured = [],
          hasLogin = false,
          listenHost = listenHost,
          machineName = { null },
        ) shouldBe ["localhost"]
      }
    }

    "listed hosts, or a login, should leave the list as configured, without looking up the machine's name" {
      fun noLookup(): String = error("looked up")

      BaseOptions.allowedHostsOf(
        configured = ["dash.example"],
        hasLogin = false,
        listenHost = "0.0.0.0",
        machineName = ::noLookup,
      ) shouldBe ["dash.example"]
      BaseOptions.allowedHostsOf(
        configured = [],
        hasLogin = true,
        listenHost = "0.0.0.0",
        machineName = ::noLookup,
      ).shouldBeEmpty()
    }

    "the dashboard's allowed hosts should be resolved and logged at startup, naming the setting for the default" {
      var options: ProxyOptions? = null
      val messages =
        captureLogs<ProxyOptions>(Level.INFO) { options = proxyOptions(["--dashboard"]) }.map { it.formattedMessage }

      options.shouldNotBeNull().dashboardAllowedHosts.first() shouldBe "localhost"
      messages.single { it.startsWith("dashboard.allowedHosts: localhost") }.apply {
        this shouldContain "by default without a login"
        this shouldContain "set proxy.dashboard.allowedHosts"
      }
    }

    "with a login, the dashboard should answer to any host name, and its startup line say why" {
      var options: ProxyOptions? = null
      val messages =
        captureLogs<ProxyOptions>(Level.INFO) {
          options = proxyOptions(["--dashboard", "-Dproxy.dashboard.password=$LOGIN_PASSWORD"])
        }.map { it.formattedMessage }

      options.shouldNotBeNull().dashboardAllowedHosts.shouldBeEmpty()
      messages shouldContainElement "dashboard.allowedHosts: any host name, since the login guards the dashboard"
    }

    "listed hosts should be the dashboard's whether or not it has a login" {
      proxyOptionsFromConfig(
        """proxy.dashboard { enabled = true, allowedHosts = ["dash.example"], password = "$LOGIN_PASSWORD" }""",
      ).dashboardAllowedHosts shouldBe ["dash.example"]
      proxyOptionsFromConfig("""proxy.dashboard { enabled = true, allowedHosts = ["dash.example"] }""")
        .dashboardAllowedHosts shouldBe ["dash.example"]
    }

    // ==================== Refresh, Path History, and Activity ====================

    // The dashboard's push loop waits refreshIntervalSecs between pushes; at 0 the wait returns at once, so the loop
    // spun a thread at 100%.
    "a non-positive dashboard refreshIntervalSecs should be rejected when the dashboard is enabled" {
      val exception = shouldThrow<IllegalArgumentException> {
        proxyOptions(["--dashboard", "-Dproxy.dashboard.refreshIntervalSecs=0"])
      }
      exception.message shouldContain "refreshIntervalSecs"
    }

    "a dashboard refreshIntervalSecs of 0 should be accepted while the dashboard is off" {
      proxyOptions(["-Dproxy.dashboard.refreshIntervalSecs=0"]).dashboardEnabled.shouldBeFalse()
    }

    // At 0 no path would keep any scrape, leaving the History column and each agent's Recent scrapes empty, and the
    // activity feed would keep no line.
    "a non-positive dashboard pathHistorySize, departedPathRetentionSecs, or activityLogSize should be rejected" {
      for (name in ["pathHistorySize", "departedPathRetentionSecs", "activityLogSize"]) {
        shouldThrow<IllegalArgumentException> {
          proxyOptions(["--dashboard", "-Dproxy.dashboard.$name=0"])
        }.message shouldContain name
      }
    }

    "the dashboard's path history and activity settings should be logged at startup when the dashboard is enabled" {
      captureLogs<ProxyOptions>(Level.INFO) { proxyOptions(["--dashboard"]) }
        .map { it.formattedMessage }
        .apply {
          this shouldContainElement "dashboard.pathHistorySize: 20"
          this shouldContainElement "dashboard.departedPathRetentionSecs: 3600"
          this shouldContainElement "dashboard.activityLogSize: 500"
        }
    }

    // What the proxy keeps of every agent's state together for agent screens, in MiB as RelayFootprint estimates it.
    "agentScreensMaxMBytes should default to 96, be read from the config, and be logged while the dashboard is on" {
      proxyOptions([]).configVals.proxy.dashboard.agentScreensMaxMBytes shouldBe 96
      var options: ProxyOptions? = null
      captureLogs<ProxyOptions>(Level.INFO) {
        options = proxyOptions(["--dashboard", "-Dproxy.dashboard.agentScreensMaxMBytes=200"])
      }.map { it.formattedMessage } shouldContainElement "dashboard.agentScreensMaxMBytes: 200"
      options.shouldNotBeNull().configVals.proxy.dashboard.agentScreensMaxMBytes shouldBe 200
      proxyOptionsFromConfig("proxy.dashboard.agentScreensMaxMBytes = 32", extraArgs = ["--dashboard"])
        .configVals.proxy.dashboard.agentScreensMaxMBytes shouldBe 32
    }

    // Like the dashboard's other sizes, it has no unlimited: at 0 no agent's state could be kept.
    "a non-positive agentScreensMaxMBytes should be refused while the dashboard is on, 0 included" {
      for (value in [0, -1]) {
        shouldThrow<IllegalArgumentException> {
          proxyOptions(["--dashboard", "-Dproxy.dashboard.agentScreensMaxMBytes=$value"])
        }.message shouldContain "dashboard.agentScreensMaxMBytes must be > 0: $value"
      }
      proxyOptions(["-Dproxy.dashboard.agentScreensMaxMBytes=0"]).dashboardEnabled.shouldBeFalse()
    }

    // ==================== Dashboard links ====================

    // A list, so only a config file sets it. Parsed once, here, so ProxyOptions must keep what it parsed: a property
    // initializer below the init block would empty it again.
    "dashboard links should be parsed from the config file in order, and logged by name" {
      val config =
        """
        proxy.dashboard.links = [
          { name = "Prometheus", url = "http://prometheus:9090/graph?g0.expr=up%7Bjob%3D%22{label.job}%22%7D" }
          { name = "Runbook", url = "https://runbooks.example.com/{path}" }
        ]
        """
      var options: ProxyOptions? = null
      captureLogs<ProxyOptions>(Level.INFO) { options = proxyOptionsFromConfig(config, extraArgs = ["--dashboard"]) }
        .map { it.formattedMessage } shouldContainElement "dashboard.links: Prometheus, Runbook"
      options.shouldNotBeNull().dashboardLinks.map { it.name } shouldBe ["Prometheus", "Runbook"]
      proxyOptions(["--dashboard"]).dashboardLinks.shouldBeEmpty()
    }

    // Config-only, so failOnInvalidConfig is how a standalone proxy reports it: one Invalid configuration line, naming
    // the link (PathLinkTest has each refusal). Unchecked with the dashboard off, as its other settings are.
    "a dashboard link the dashboard can't render should fail startup, naming it, while the dashboard is on" {
      val links = """proxy.dashboard.links = [{ name = "Grafana", url = "https://g.example.com/d?job={foo}" }]"""
      shouldThrow<ConfigLoadException> {
        failOnInvalidConfig(embedded = true) { proxyOptionsFromConfig(links, extraArgs = ["--dashboard"]) }
      }.message shouldStartWith "Invalid configuration: proxy.dashboard.links link 'Grafana' has an unknown placeholder"
      proxyOptionsFromConfig(links).dashboardLinks.shouldBeEmpty()
    }

    // The key is optional, as config/config.conf declares it; PathLinkTest has how it is matched.
    "a dashboard link's icon should be read from the config file, and logged with the link" {
      val config =
        """
        proxy.dashboard.links = [
          { name = "Grafana", url = "https://g.example.com/d?job={label.job}", icon = "grafana" }
          { name = "Runbook", url = "https://runbooks.example.com/{path}" }
        ]
        """
      var options: ProxyOptions? = null
      captureLogs<ProxyOptions>(Level.INFO) { options = proxyOptionsFromConfig(config, extraArgs = ["--dashboard"]) }
        .map { it.formattedMessage } shouldContainElement "dashboard.links: Grafana (grafana icon), Runbook"
      options.shouldNotBeNull().dashboardLinks.map { it.icon } shouldBe [LinkIcon.GRAFANA, null]
    }

    "a dashboard link with an icon the dashboard doesn't have should fail startup, naming it" {
      val links = """proxy.dashboard.links = [{ name = "Logs", url = "https://logs.example.com", icon = "loki" }]"""
      shouldThrow<ConfigLoadException> {
        failOnInvalidConfig(embedded = true) { proxyOptionsFromConfig(links, extraArgs = ["--dashboard"]) }
      }.message shouldStartWith
        "Invalid configuration: proxy.dashboard.links link 'Logs' has an unknown icon 'loki'; use prometheus or grafana"
    }

    // ==================== Dashboard screens ====================

    // A list, so only a config file sets it, as links are. Each is logged by name with where it opens, not the proxy's
    // own tab, which every page has.
    "dashboard screens should be parsed from the config file in order, and logged with where each opens" {
      val config =
        """
        proxy.dashboard.screens = [
          { name = "Grafana", url = "http://g:3000", start = "/d/x?kiosk" }
          { name = "agent-east", url = "http://a:8095/dashboard" }
        ]
        """
      var options: ProxyOptions? = null
      captureLogs<ProxyOptions>(Level.INFO) { options = proxyOptionsFromConfig(config, extraArgs = ["--dashboard"]) }
        .map { it.formattedMessage } shouldContainElement
        "dashboard.screens: Grafana (http://g:3000/d/x?kiosk), agent-east (http://a:8095/dashboard)"
      options.shouldNotBeNull().dashboardScreens.map { it.id } shouldBe ["grafana", "agent-east"]
    }

    // The links are parsed with the screens, so a link into a listed screen's tool opens there on the screens page
    // (PathLinkTest has how a link's URL is matched to a screen).
    "a dashboard link into a listed screen's tool should open in that screen on the screens page" {
      val config =
        """
        proxy.dashboard.links = [
          { name = "Grafana", url = "http://g:3000/d/x?var-job={label.job}" }
          { name = "Runbook", url = "https://runbooks.example.com/{path}" }
        ]
        proxy.dashboard.screens = [{ name = "Grafana", url = "http://g:3000" }]
        """
      val orders = DashboardFixtures.pathView(path = "orders_metrics", labels = """{"job": "orders"}""")
      val links = proxyOptionsFromConfig(config, extraArgs = ["--dashboard"]).dashboardLinks
      links.map { it.screensLinkFor(orders) } shouldBe ["proxy+grafana/d/x?var-job=orders", null]
    }

    "with no dashboard screens, startup should log none" {
      var options: ProxyOptions? = null
      captureLogs<ProxyOptions>(Level.INFO) { options = proxyOptions(["--dashboard"]) }
        .map { it.formattedMessage } shouldContainElement "dashboard.screens: (none)"
      options.shouldNotBeNull().dashboardScreens.shouldBeEmpty()
    }

    // ScreenTest has each refusal; this is how a standalone proxy reports one, and that it waits for the dashboard.
    "a dashboard screen the page can't use should fail startup, naming it, while the dashboard is on" {
      val screens = """proxy.dashboard.screens = [{ name = "Grafana", url = "ftp://g.example.com" }]"""
      shouldThrow<ConfigLoadException> {
        failOnInvalidConfig(embedded = true) { proxyOptionsFromConfig(screens, extraArgs = ["--dashboard"]) }
      }.message shouldBe
        "Invalid configuration: proxy.dashboard.screens screen 'Grafana' has a url that isn't an absolute http or " +
        "https URL: ftp://g.example.com"
      proxyOptionsFromConfig(screens).dashboardScreens.shouldBeEmpty()
    }

    // The schema gives url an empty default, so an unset variable reaches the check that names the entry rather than
    // failing in the config loader with a message that names none.
    "a dashboard screen whose url reads an unset variable should fail startup, naming the screen" {
      val screens = $$"""proxy.dashboard.screens = [{ name = "Grafana", url = ${?SCREENS_TEST_UNSET} }]"""
      shouldThrow<ConfigLoadException> {
        failOnInvalidConfig(embedded = true) { proxyOptionsFromConfig(screens, extraArgs = ["--dashboard"]) }
      }.message shouldBe
        "Invalid configuration: proxy.dashboard.screens screen 'Grafana' has no url; is the variable it reads set?"
    }

    // The screens page is at /screens, so a dashboard based there too would answer for both on one route, and the
    // page's proxy tab would frame the page itself. Agent screens serve the page too.
    "a dashboard path of /screens with screens listed, or agent screens on, should fail startup, naming the setting" {
      val screens = """proxy.dashboard.screens = [{ name = "Grafana", url = "http://g:3000" }]"""
      val refusal =
        "Invalid configuration: proxy.dashboard.path /screens is where the screens page is served; give the " +
          "dashboard another path, or list no screens and leave agentScreens off"
      ["screens", "/screens", "/screens/"].forEach { path ->
        shouldThrow<ConfigLoadException> {
          failOnInvalidConfig(embedded = true) {
            proxyOptionsFromConfig(screens, extraArgs = ["--dashboard", "--dashboard_path", path])
          }
        }.message shouldBe refusal
      }
      shouldThrow<ConfigLoadException> {
        failOnInvalidConfig(embedded = true) {
          proxyOptions(["--dashboard", "--dashboard_path", "screens", "-Dproxy.dashboard.agentScreens=true"])
        }
      }.message shouldBe refusal
      // Without screens or agent screens there's no page, so the path is the dashboard's to take.
      proxyOptions(["--dashboard", "--dashboard_path", "screens"]).dashboardPath shouldBe "screens"
    }

    // ==================== Trusted proxies ====================

    // A list, so only a config file sets it, as links are; TrustedProxiesTest has each rule.
    "dashboard trustedProxies should be parsed from the config file and logged, while the dashboard is on" {
      val config = """proxy.dashboard.trustedProxies = ["10.0.0.5", "10.1.0.0/16"]"""
      var options: ProxyOptions? = null
      captureLogs<ProxyOptions>(Level.INFO) { options = proxyOptionsFromConfig(config, extraArgs = ["--dashboard"]) }
        .map { it.formattedMessage } shouldContainElement "dashboard.trustedProxies: 10.0.0.5, 10.1.0.0/16"
      options.shouldNotBeNull().dashboardTrustedProxies.entries shouldBe ["10.0.0.5", "10.1.0.0/16"]
      captureLogs<ProxyOptions>(Level.INFO) { proxyOptions(["--dashboard"]) }
        .map { it.formattedMessage } shouldContainElement "dashboard.trustedProxies: (none)"
    }

    // Config-only, so failOnInvalidConfig is how a standalone proxy reports it, naming the entry. Unchecked with the
    // dashboard off, as its other settings are.
    "a dashboard trustedProxies entry that isn't an IP address or a CIDR range should fail startup" {
      val config = """proxy.dashboard.trustedProxies = ["10.0.0.5", "nginx"]"""
      shouldThrow<ConfigLoadException> {
        failOnInvalidConfig(embedded = true) { proxyOptionsFromConfig(config, extraArgs = ["--dashboard"]) }
      }.message shouldBe
        "Invalid configuration: proxy.dashboard.trustedProxies entry 'nginx' isn't an IP address or a CIDR range, " +
        "such as 10.0.0.5 or 10.1.0.0/16"
      proxyOptionsFromConfig(config).dashboardTrustedProxies.entries.shouldBeEmpty()
    }

    // ==================== Login ====================

    // A password turns the login on; the username is admin until it's set, as Grafana's is.
    "the dashboard's login should be off, with the username admin, until a password is set" {
      proxyOptions(["--dashboard"]).apply {
        dashboardUsername shouldBe "admin"
        dashboardPassword shouldBe ""
      }
    }

    "a password should turn the login on, logged with its username and the password masked" {
      var options: ProxyOptions? = null
      val logs =
        captureLogs<ProxyOptions>(Level.INFO) {
          options = proxyOptions(["--dashboard", "-Dproxy.dashboard.password=$LOGIN_PASSWORD"])
        }
      options.shouldNotBeNull().dashboardPassword shouldBe LOGIN_PASSWORD
      val messages = logs.map { it.formattedMessage }
      messages shouldContainElement "dashboard login: on, dashboardUsername: admin, dashboardPassword: ***"
      messages.none { LOGIN_PASSWORD in it }.shouldBeTrue()
      // With a login, the warning about an unauthenticated dashboard on every interface gives way to a note that the
      // login crosses the network over plain HTTP.
      logs.none { it.level == Level.WARN && "no authentication" in it.formattedMessage }.shouldBeTrue()
      messages.any { "plain HTTP" in it }.shouldBeTrue()
    }

    "the login's username should be settable in the config file" {
      val config = """proxy.dashboard { username = "ops", password = "$LOGIN_PASSWORD" }"""
      proxyOptionsFromConfig(config, extraArgs = ["--dashboard"]).dashboardUsername shouldBe "ops"
    }

    // A blank DASHBOARD_USERNAME, as Compose's ${DASHBOARD_USER:-} gives with the variable unset, or a Kubernetes env
    // entry with an empty value, counts as unset, as a blank PROXY_HOSTNAME does: as a value, it replaced admin, and
    // with a password set the proxy and the agent refused to start on an empty username (December 16 review, #46).
    // System.getenv can't be set in-process, so the helper takes the variable's value.
    "a blank DASHBOARD_USERNAME should leave the config's username in place" {
      assertSoftly {
        ["", " ", "\t"].forEach { blank ->
          dashboardUsernameOf(envValue = blank, configured = "admin") shouldBe "admin"
          dashboardUsernameOf(envValue = blank, configured = "ops") shouldBe "ops"
        }
        dashboardUsernameOf(envValue = null, configured = "ops") shouldBe "ops"
        dashboardUsernameOf(envValue = "viewer", configured = "ops") shouldBe "viewer"
      }
    }

    "without a login, a dashboard on all interfaces should warn, naming the password as a remedy" {
      captureLogs<ProxyOptions>(Level.INFO) { proxyOptions(["--dashboard"]) }
        .single { it.level == Level.WARN && "no authentication" in it.formattedMessage }
        .formattedMessage shouldContain "proxy.dashboard.password (DASHBOARD_PASSWORD)"
    }

    // A colon would move where Basic Auth splits the username from the password, and a control character, such as a
    // secret file's trailing newline, is one no browser sends, so the login could never match.
    "a login the dashboard can't check should fail startup, naming no value" {
      val cases =
        mapOf(
          """username = "", password = "$LOGIN_PASSWORD"""" to "proxy.dashboard.username (DASHBOARD_USERNAME) is empty",
          """username = "ops:team", password = "$LOGIN_PASSWORD"""" to "username can't contain a colon",
          """username = "ops\tteam", password = "$LOGIN_PASSWORD"""" to "username contains a control character",
          """password = "$LOGIN_PASSWORD\n"""" to "password contains a control character",
        )
      cases.forEach { (settings, problem) ->
        shouldThrow<IllegalArgumentException> {
          proxyOptionsFromConfig("proxy.dashboard { $settings }", extraArgs = ["--dashboard"])
        }.message.shouldNotBeNull().apply {
          this shouldContain problem
          this shouldNotContain LOGIN_PASSWORD
        }
      }
    }

    "without a password, the login's username should go unchecked, since it isn't used" {
      proxyOptionsFromConfig("""proxy.dashboard.username = "ops:team" """, extraArgs = ["--dashboard"])
        .dashboardPassword shouldBe ""
    }

    // ==================== Framing ====================

    // Framing is allowed by default, which loosens what #563 refused, so the log says so, and names the setting.
    "framing should be logged while it's on, the default, and only with the dashboard on" {
      fun framingLines(args: List<String>) =
        captureLogs<ProxyOptions>(Level.INFO) { proxyOptions(args) }
          .map { it.formattedMessage }
          .filter { it.startsWith("dashboard framing") }

      framingLines(["--dashboard"]) shouldBe [PROXY_FRAMING_LINE]
      framingLines(["--dashboard", "-Dproxy.dashboard.framingEnabled=false"]).shouldBeEmpty()
      framingLines([]).shouldBeEmpty()
    }

    // Off, with screens listed, the dashboard still lets its own /screens frame it, so the log says what false means
    // there; with framing on, the line it always logs says enough.
    "with framing off and screens listed, startup should say /screens still shows the dashboard" {
      val screens = """proxy.dashboard.screens = [{ name = "Grafana", url = "http://g:3000" }]"""

      fun framingLines(args: List<String>) =
        captureLogs<ProxyOptions>(Level.INFO) { proxyOptionsFromConfig(screens, extraArgs = args) }
          .map { it.formattedMessage }
          .filter { it.startsWith("dashboard framing") }

      framingLines(["--dashboard", "-Dproxy.dashboard.framingEnabled=false"]) shouldBe
        [
          "dashboard framing: refused, but for /screens, which shows the dashboard from its own origin " +
            "(proxy.dashboard.framingEnabled = false)",
        ]
      framingLines(["--dashboard"]) shouldBe [PROXY_FRAMING_LINE]
      framingLines(["-Dproxy.dashboard.framingEnabled=false"]).shouldBeEmpty()
    }
  }

  private companion object {
    const val LOGIN_PASSWORD = "s3cret-Passw0rd"
    const val PROXY_FRAMING_LINE =
      "dashboard framing: on; any web page can show the dashboard in a frame; " +
        "set proxy.dashboard.framingEnabled = false to refuse it"
  }
}
