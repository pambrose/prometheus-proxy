@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import ch.qos.logback.classic.Level
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain as shouldContainElement
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.every
import io.mockk.spyk
import io.prometheus.common.BaseOptions.Companion.failOnInvalidConfig
import io.prometheus.common.ConfigLoadException
import io.prometheus.common.TestPorts.PROMETHEUS_PORT
import io.prometheus.common.TestPorts.PROXY_AGENT_PORT
import io.prometheus.common.TestPorts.PROXY_HTTP_PORT
import io.prometheus.common.captureLogs
import io.prometheus.common.proxyOptions
import io.prometheus.common.dashboard.Framing
import io.prometheus.common.proxyOptionsFromConfig

@Suppress("LargeClass")
class ProxyOptionsTest : StringSpec() {
  // One of the proxy's Long gRPC settings: its flag, its proxy.grpc key, what the options resolve it to, and a value of
  // its own, so a setting wired to another's flag or key reads another's value.
  private class GrpcSetting(
    val flag: String,
    val key: String,
    val value: Long,
    val resolved: (ProxyOptions) -> Long,
  )

  private val grpcSettings =
    [
      GrpcSetting("--handshake_timeout_secs", "handshakeTimeoutSecs", 11) { it.handshakeTimeoutSecs },
      GrpcSetting("--keepalive_time_secs", "keepAliveTimeSecs", 12) { it.keepAliveTimeSecs },
      GrpcSetting("--keepalive_timeout_secs", "keepAliveTimeoutSecs", 13) { it.keepAliveTimeoutSecs },
      GrpcSetting("--permit_keepalive_time_secs", "permitKeepAliveTimeSecs", 14) { it.permitKeepAliveTimeSecs },
      GrpcSetting("--max_connection_idle_secs", "maxConnectionIdleSecs", 15) { it.maxConnectionIdleSecs },
      GrpcSetting("--max_connection_age_secs", "maxConnectionAgeSecs", 16) { it.maxConnectionAgeSecs },
      GrpcSetting("--max_connection_age_grace_secs", "maxConnectionAgeGraceSecs", 17) { it.maxConnectionAgeGraceSecs },
    ]

  init {
    // ==================== Default Values ====================

    "default proxyPort should be $PROXY_HTTP_PORT" {
      val options = proxyOptions([])
      options.proxyPort shouldBe PROXY_HTTP_PORT
    }

    "default proxyAgentPort should be $PROXY_AGENT_PORT" {
      val options = proxyOptions([])
      options.proxyAgentPort shouldBe PROXY_AGENT_PORT
    }

    "dashboardAgentScreens should be off while the dashboard is off, whatever the setting" {
      proxyOptions(["-Dproxy.dashboard.agentScreens=true"]).dashboardAgentScreens.shouldBeFalse()
      proxyOptions(["--dashboard", "-Dproxy.dashboard.agentScreens=true"]).dashboardAgentScreens.shouldBeTrue()
    }

    // Agent screens are the page's tabs too, so they serve it with no screens listed, and with framing off, let it
    // frame the dashboard, from its own origin only.
    "hasScreensPage should be on with screens listed or agent screens on, and the framing follow it" {
      proxyOptions(["--dashboard"]).apply {
        hasScreensPage.shouldBeFalse()
        dashboardFraming shouldBe Framing.ANY
      }
      proxyOptions(["--dashboard", "-Dproxy.dashboard.agentScreens=true"]).hasScreensPage.shouldBeTrue()
      proxyOptions(["-Dproxy.dashboard.agentScreens=true"]).hasScreensPage.shouldBeFalse()
      proxyOptions(["--dashboard", "-Dproxy.dashboard.framingEnabled=false"]).dashboardFraming shouldBe
        Framing.NONE
      proxyOptions(
        ["--dashboard", "-Dproxy.dashboard.agentScreens=true", "-Dproxy.dashboard.framingEnabled=false"],
      ).dashboardFraming shouldBe Framing.SAME_ORIGIN
    }

    "agentScreensWarning should name the missing password only when agent screens are on without one" {
      proxyOptions(["--dashboard", "-Dproxy.dashboard.agentScreens=true"]).agentScreensWarning()
        .shouldNotBeNull() shouldContain "proxy.dashboard.password"
      proxyOptions(["--dashboard", "-Dproxy.dashboard.agentScreens=true", "-Dproxy.dashboard.password=pw"])
        .agentScreensWarning().shouldBeNull()
      proxyOptions(["--dashboard"]).agentScreensWarning().shouldBeNull()
      // A password from DASHBOARD_PASSWORD, which the options resolve over the config's, is one too.
      val fromEnvironment =
        spyk(proxyOptions(["--dashboard", "-Dproxy.dashboard.agentScreens=true"])) {
          every { dashboardPassword } returns "from-env"
        }
      fromEnvironment.agentScreensWarning().shouldBeNull()
    }

    "sdEnabled should default to false" {
      val options = proxyOptions([])
      options.sdEnabled.shouldBeFalse()
    }

    // Reflection lets any peer that reaches the agent port list the proxy's API, so it is off unless asked for.
    "reflectionDisabled should default to true" {
      val options = proxyOptions([])
      options.reflectionDisabled.shouldBeTrue()
    }

    "reflection should be re-enabled by proxy.reflectionDisabled=false" {
      val options = proxyOptions(["-Dproxy.reflectionDisabled=false"])
      options.reflectionDisabled.shouldBeFalse()
    }

    "handshakeTimeoutSecs should default to -1" {
      val options = proxyOptions([])
      options.handshakeTimeoutSecs shouldBe -1L
    }

    "permitKeepAliveWithoutCalls should default to false" {
      val options = proxyOptions([])
      options.permitKeepAliveWithoutCalls.shouldBeFalse()
    }

    "maxConnectionIdleSecs should default to -1" {
      val options = proxyOptions([])
      options.maxConnectionIdleSecs shouldBe -1L
    }

    "maxConnectionAgeSecs should default to -1" {
      val options = proxyOptions([])
      options.maxConnectionAgeSecs shouldBe -1L
    }

    "maxConnectionAgeGraceSecs should default to -1" {
      val options = proxyOptions([])
      options.maxConnectionAgeGraceSecs shouldBe -1L
    }

    // ==================== Command-Line Override Tests ====================

    "proxyPort should be settable via -p flag" {
      val options = proxyOptions(["-p", "$PROMETHEUS_PORT"])
      options.proxyPort shouldBe PROMETHEUS_PORT
    }

    "proxyAgentPort should be settable via -a flag" {
      val options = proxyOptions(["-a", "50052"])
      options.proxyAgentPort shouldBe 50052
    }

    "sdEnabled should be settable via command line" {
      val options = proxyOptions(
        ["--sd_enabled", "--sd_path", "/sd", "--sd_target_prefix", "http://proxy:$PROXY_HTTP_PORT"],
      )
      options.sdEnabled.shouldBeTrue()
      options.sdPath shouldBe "/sd"
      options.sdTargetPrefix shouldBe "http://proxy:$PROXY_HTTP_PORT"
    }

    // Reflection is off by default, so each flag test first turns it on in config; the flag has to win over config.
    "reflectionDisabled should be settable via --ref_disabled" {
      val options = proxyOptions(["-Dproxy.reflectionDisabled=false", "--ref_disabled"])
      options.reflectionDisabled.shouldBeTrue()
    }

    "reflectionDisabled should accept hyphenated variant --ref-disabled" {
      val options = proxyOptions(["-Dproxy.reflectionDisabled=false", "--ref-disabled"])
      options.reflectionDisabled.shouldBeTrue()
    }

    // ==================== gRPC Configuration Tests ====================

    "each gRPC setting should be read from its proxy.grpc key" {
      val options =
        proxyOptions(
          grpcSettings.map { "-Dproxy.grpc.${it.key}=${it.value}" } + "-Dproxy.grpc.permitKeepAliveWithoutCalls=true",
        )

      grpcSettings.forEach { setting -> withClue(setting.key) { setting.resolved(options) shouldBe setting.value } }
      options.permitKeepAliveWithoutCalls.shouldBeTrue()
    }

    // Each flag given with a config value of its own, 100 past the flag's, which it must win over.
    "each gRPC setting's flag should win over its proxy.grpc key" {
      val options =
        proxyOptions(
          grpcSettings.flatMap {
            listOf(it.flag, "${it.value}", "-Dproxy.grpc.${it.key}=${it.value + 100}")
          } + listOf("--permit_keepalive_without_calls", "-Dproxy.grpc.permitKeepAliveWithoutCalls=false"),
        )

      grpcSettings.forEach { setting -> withClue(setting.flag) { setting.resolved(options) shouldBe setting.value } }
      options.permitKeepAliveWithoutCalls.shouldBeTrue()
    }

    // The Int and String options resolve as the Long ones do: the flag, then the environment, then the config, whose
    // order BaseOptionsTest checks with the environment given.
    "a flag should win over the config for an Int and a String option, and the config apply without one" {
      val configured = listOf("-Dproxy.http.port=$PROMETHEUS_PORT", "-Dproxy.service.discovery.path=config-sd")

      proxyOptions(configured).apply {
        proxyPort shouldBe PROMETHEUS_PORT
        sdPath shouldBe "config-sd"
      }
      proxyOptions(configured + listOf("--port", "$PROXY_HTTP_PORT", "--sd_path", "flag-sd")).apply {
        proxyPort shouldBe PROXY_HTTP_PORT
        sdPath shouldBe "flag-sd"
      }
    }

    "service discovery should be turned on, and its path and target set, by proxy.service.discovery" {
      val options =
        proxyOptions(
          [
            "-Dproxy.service.discovery.enabled=true",
            "-Dproxy.service.discovery.path=config-sd",
            "-Dproxy.service.discovery.targetPrefix=proxy.example.com:$PROXY_HTTP_PORT",
          ],
        )

      options.sdEnabled.shouldBeTrue()
      options.sdPath shouldBe "config-sd"
      options.sdTargetPrefix shouldBe "proxy.example.com:$PROXY_HTTP_PORT"
      options.sdTarget shouldBe SdTarget("proxy.example.com:$PROXY_HTTP_PORT", null, "")
    }

    // ==================== Item 27: Bounds Validation ====================
    // ProxyOptions now fails fast on out-of-range ports and gRPC timeouts during construction,
    // instead of surfacing opaque Ktor/gRPC builder exceptions later at server startup.

    "proxyPort of 0 should be rejected" {
      val exception = shouldThrow<IllegalArgumentException> { proxyOptions(["--port", "0"]) }
      exception.message shouldContain "proxyPort"
    }

    "proxyPort above 65535 should be rejected" {
      shouldThrow<IllegalArgumentException> { proxyOptions(["--port", "70000"]) }
    }

    // adminPort/metricsPort were previously unvalidated, unlike proxyPort/proxyAgentPort, so an
    // out-of-range value surfaced only as an opaque bind failure. Validate them consistently.
    "adminPort of 0 should be rejected" {
      val exception = shouldThrow<IllegalArgumentException> { proxyOptions(["--admin_port", "0"]) }
      exception.message shouldContain "adminPort"
    }

    "adminPort above 65535 should be rejected" {
      shouldThrow<IllegalArgumentException> { proxyOptions(["--admin_port", "70000"]) }
    }

    "metricsPort of 0 should be rejected" {
      val exception = shouldThrow<IllegalArgumentException> { proxyOptions(["--metrics_port", "0"]) }
      exception.message shouldContain "metricsPort"
    }

    "metricsPort above 65535 should be rejected" {
      shouldThrow<IllegalArgumentException> { proxyOptions(["--metrics_port", "70000"]) }
    }

    // common-utils 6.0.0 binds an admin or metrics server given no host to loopback alone, so the proxy names one:
    // every interface, as before, unless a setting says otherwise.
    "adminHost and metricsHost should default to every interface and be settable from the command line" {
      proxyOptions([]).run {
        adminHost shouldBe "0.0.0.0"
        metricsHost shouldBe "0.0.0.0"
      }
      proxyOptions(["--admin_host", "127.0.0.1", "--metrics_host", "::1"]).run {
        adminHost shouldBe "127.0.0.1"
        metricsHost shouldBe "::1"
      }
      proxyOptions(["-Dproxy.admin.host=10.0.0.1", "-Dproxy.metrics.host=10.0.0.2"]).run {
        adminHost shouldBe "10.0.0.1"
        metricsHost shouldBe "10.0.0.2"
      }
    }

    "a blank adminHost or metricsHost should be rejected" {
      shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.admin.host="]) }
        .message shouldContain "adminHost is blank"
      shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.metrics.host="]) }
        .message shouldContain "metricsHost is blank"
    }

    "proxyAgentPort of 0 should be rejected" {
      val exception = shouldThrow<IllegalArgumentException> { proxyOptions(["--agent_port", "0"]) }
      exception.message shouldContain "proxyAgentPort"
    }

    "a zero gRPC handshake timeout should be rejected" {
      val exception = shouldThrow<IllegalArgumentException> { proxyOptions(["--handshake_timeout_secs", "0"]) }
      exception.message shouldContain "handshakeTimeoutSecs"
    }

    "a zero gRPC max-connection-idle timeout should be rejected" {
      shouldThrow<IllegalArgumentException> { proxyOptions(["--max_connection_idle_secs", "0"]) }
    }

    "the -1 sentinel should be accepted for gRPC timeouts" {
      val options = proxyOptions(["--handshake_timeout_secs", "-1"])
      options.handshakeTimeoutSecs shouldBe -1L
    }

    "a zero gRPC keepalive time should be rejected" {
      val exception = shouldThrow<IllegalArgumentException> { proxyOptions(["--keepalive_time_secs", "0"]) }
      exception.message shouldContain "keepAliveTimeSecs"
    }

    "a zero gRPC keepalive timeout should be rejected" {
      val exception = shouldThrow<IllegalArgumentException> { proxyOptions(["--keepalive_timeout_secs", "0"]) }
      exception.message shouldContain "keepAliveTimeoutSecs"
    }

    "the -1 sentinel should be accepted for gRPC keepalive timeouts" {
      val options = proxyOptions(["--keepalive_time_secs", "-1", "--keepalive_timeout_secs", "-1"])
      options.keepAliveTimeSecs shouldBe -1L
      options.keepAliveTimeoutSecs shouldBe -1L
    }

    // A gRPC timeout is logged as its value, or, left at the -1 sentinel, as the gRPC default it keeps. The keepalive
    // settings are logged by BaseOptions, hence the capture of every io.prometheus logger.
    "gRPC timeouts should be logged as their value, or as the default the -1 sentinel keeps" {
      val lines =
        captureLogs("io.prometheus", Level.INFO) { proxyOptions(["--handshake_timeout_secs", "60"]) }
          .map { it.formattedMessage }

      lines shouldContainElement "grpc.handshakeTimeoutSecs: 60"
      lines shouldContainElement "grpc.maxConnectionIdleSecs: default (INT_MAX)"
      lines shouldContainElement "grpc.keepAliveTimeSecs: default (gRPC default)"
    }

    // These internal config values are positive durations/sizes; a 0/negative would otherwise
    // surface as silent misbehavior (busy-loop, immediate eviction, all-content-rejected) rather
    // than a clear startup error.

    "a non-positive staleAgentCheckPauseSecs should be rejected" {
      val exception =
        shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.internal.staleAgentCheckPauseSecs=0"]) }
      exception.message shouldContain "staleAgentCheckPauseSecs"
    }

    // Checked at startup, since tracing is built on the first call.
    "a Zipkin sample rate it can't keep should be rejected, and 0 and 0.01 to 1 taken" {
      ["-0.5", "0.005", "1.5"].forEach { rate ->
        val exception =
          shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.internal.zipkin.sampleRate=$rate"]) }
        exception.message shouldContain "internal.zipkin.sampleRate"
      }
      ["0", "0.01", "0.25", "1"].forEach { rate ->
        proxyOptions(["-Dproxy.internal.zipkin.sampleRate=$rate"]).configVals.proxy.internal.zipkin.sampleRate shouldBe
          rate.toDouble()
      }
    }

    // Brave refuses an empty name, but only as tracing is built, on the first call, so the proxy started and then no
    // agent could connect, at a sample rate of 0 too. With tracing off the name isn't used, and Brave takes a blank
    // one.
    "an empty Zipkin service name should be rejected while tracing is on, and taken while it's off" {
      val tracing = "-Dproxy.internal.zipkin.enabled=true"
      val unnamed = "-Dproxy.internal.zipkin.serviceName="
      [[tracing, unnamed], [tracing, unnamed, "-Dproxy.internal.zipkin.sampleRate=0"]].forEach { args ->
        shouldThrow<IllegalArgumentException> { proxyOptions(args) }.message shouldBe
          "proxy.internal.zipkin.serviceName must not be empty while tracing is on"
      }
      proxyOptions([unnamed]).configVals.proxy.internal.zipkin.serviceName shouldBe ""
      proxyOptions([tracing, "$unnamed "]).configVals.proxy.internal.zipkin.serviceName shouldBe " "
      proxyOptions([tracing]).configVals.proxy.internal.zipkin.serviceName shouldBe "prometheus-proxy"
    }

    "a non-positive maxAgentInactivitySecs should be rejected" {
      val exception =
        shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.internal.maxAgentInactivitySecs=0"]) }
      exception.message shouldContain "maxAgentInactivitySecs"
    }

    // 0 is a valid "reject all content" limit (used by the zip-bomb test), so only negatives reject.
    "a negative maxUnzippedContentSizeMBytes should be rejected" {
      val exception =
        shouldThrow<IllegalArgumentException> {
          proxyOptions(["-Dproxy.internal.maxUnzippedContentSizeMBytes=-1"])
        }
      exception.message shouldContain "maxUnzippedContentSizeMBytes"
    }

    "a zero maxUnzippedContentSizeMBytes should be accepted (reject-all limit)" {
      val options = proxyOptions(["-Dproxy.internal.maxUnzippedContentSizeMBytes=0"])
      options.configVals.proxy.internal.maxUnzippedContentSizeMBytes shouldBe 0
    }

    // Finding 11: maxZippedContentSizeMBytes is used in chunked-transfer size math but its sibling
    // maxUnzippedContentSizeMBytes was the only one validated. Mirror the sibling: reject negatives,
    // allow 0 as a degenerate reject-all limit.
    "Finding 11: a negative maxZippedContentSizeMBytes should be rejected" {
      val exception =
        shouldThrow<IllegalArgumentException> {
          proxyOptions(["-Dproxy.internal.maxZippedContentSizeMBytes=-1"])
        }
      exception.message shouldContain "maxZippedContentSizeMBytes"
    }

    "Finding 11: a zero maxZippedContentSizeMBytes should be accepted (reject-all limit)" {
      val options = proxyOptions(["-Dproxy.internal.maxZippedContentSizeMBytes=0"])
      options.configVals.proxy.internal.maxZippedContentSizeMBytes shouldBe 0
    }

    // ==================== Constructor Variants Tests ====================

    "list constructor should work" {
      val options = proxyOptions(["-p", "7070"])
      options.proxyPort shouldBe 7070
    }

    "configVals should be populated after construction" {
      val options = proxyOptions([])
      options.configVals.proxy.http.port shouldBe PROXY_HTTP_PORT
    }

    // ==================== KeepAlive Defaults Tests ====================

    "keepAliveTimeSecs should default to -1" {
      val options = proxyOptions([])
      options.keepAliveTimeSecs shouldBe -1L
    }

    "keepAliveTimeoutSecs should default to -1" {
      val options = proxyOptions([])
      options.keepAliveTimeoutSecs shouldBe -1L
    }

    "permitKeepAliveTimeSecs should default to -1" {
      val options = proxyOptions([])
      options.permitKeepAliveTimeSecs shouldBe -1L
    }

    // ==================== Bug #8: SD config values should be set when SD enabled ====================

    "sdPath and sdTargetPrefix should be accessible when sdEnabled is true" {
      val options = proxyOptions(
        ["--sd_enabled", "--sd_path", "/discovery", "--sd_target_prefix", "http://proxy:$PROXY_HTTP_PORT"],
      )
      options.sdEnabled.shouldBeTrue()
      options.sdPath shouldBe "/discovery"
      options.sdTargetPrefix shouldBe "http://proxy:$PROXY_HTTP_PORT"
    }

    "sdPath and sdTargetPrefix should be set when sdEnabled is false" {
      val options = proxyOptions([])
      options.sdEnabled.shouldBeFalse()
      // Values should still be assigned from config defaults (even when SD disabled)
      // Bug #8 fix ensures these values are logged regardless of sdEnabled state
      options.sdPath shouldBe options.configVals.proxy.service.discovery.path
      options.sdTargetPrefix shouldBe options.configVals.proxy.service.discovery.targetPrefix
    }

    // ==================== Service Discovery Path Validation ====================

    "an empty sdPath should be rejected when service discovery is enabled" {
      val exception =
        shouldThrow<IllegalArgumentException> {
          proxyOptionsFromConfig("""proxy.service.discovery.path = "" """, extraArgs = ["--sd_enabled"])
        }
      exception.message shouldContain "sdPath names no path: ''"
    }

    // Registration reserves the SD path by its key, the path without one leading slash, as an agent's path is keyed. A
    // path of whitespace, or "/" alone, names none, and passed the empty check; "//discovery" kept a slash in its key,
    // so it matched no agent's path, and an agent could register /discovery while the SD route, which Ktor serves there
    // too, answered every scrape of it with the SD document. With service discovery on, each fails startup, which
    // failOnInvalidConfig reports for a standalone proxy as one Invalid configuration line; with it off, each is
    // harmless, as an empty one is.
    "a sdPath that names no path, or has more than one leading slash, should fail startup while discovery is on" {
      val (noPath, slashes) = "names no path" to "has more than one leading slash"
      ["/" to noPath, " " to noPath, "/ " to noPath, "//discovery" to slashes, "///discovery" to slashes]
        .forEach { (path, problem) ->
          shouldThrow<ConfigLoadException> {
            failOnInvalidConfig(embedded = true) {
              proxyOptionsFromConfig("proxy.service.discovery.path = \"$path\"", extraArgs = ["--sd_enabled"])
            }
          }.message shouldBe "Invalid configuration: sdPath $problem: '$path'"
          proxyOptionsFromConfig("proxy.service.discovery.path = \"$path\"").sdPath shouldBe path
        }
    }

    // The SD route is a route of its own, so a path of several segments serves it as one does, and no agent's path, one
    // segment, can be it.
    "a sdPath of one segment or several, with or without its leading slash, should be accepted" {
      ["discovery", "/discovery", "sd/targets", "/sd/targets"].forEach { path ->
        proxyOptionsFromConfig("proxy.service.discovery.path = \"$path\"", extraArgs = ["--sd_enabled"]).sdPath shouldBe
          path
      }
    }

    "an empty sdTargetPrefix should be rejected when service discovery is enabled" {
      val exception =
        shouldThrow<IllegalArgumentException> {
          proxyOptionsFromConfig("""proxy.service.discovery.targetPrefix = "" """, extraArgs = ["--sd_enabled"])
        }
      exception.message shouldContain "sdTargetPrefix is empty"
    }

    // Prometheus takes a service discovery target as __address__, which can't contain "/", so the URL the docs gave
    // (http://localhost:8080/) made it drop every target. The value is parsed at startup: host:port, or an http(s) URL
    // whose host:port becomes the target. Anything else is refused there, not by Prometheus at every refresh.
    "a sdTargetPrefix that is neither host:port nor an http(s) URL should be rejected when service discovery is on" {
      ["ftp://proxy:8080", "http://", "proxy/metrics", "http://proxy:8080/?x=1"].forEach { prefix ->
        shouldThrow<IllegalArgumentException> { ProxyOptions(listOf("--sd_enabled", "--sd_target_prefix", prefix)) }
          .message shouldContain "sdTargetPrefix"
      }
    }

    // A host name with an underscore, as a Compose service's may have, failed startup with service discovery on, told
    // it wasn't host:port, since the URI class leaves such a host null.
    "a sdTargetPrefix naming a host with an underscore should start service discovery" {
      ProxyOptions(listOf("--sd_enabled", "--sd_target_prefix", "prom_proxy:$PROXY_HTTP_PORT")).sdTarget shouldBe
        SdTarget("prom_proxy:$PROXY_HTTP_PORT", null, "")
    }

    // A host:port with a query or fragment passed startup and was served as the target verbatim (November #5). Set in
    // the config, it now fails a standalone proxy's startup as the values above do.
    "a configured sdTargetPrefix with a query or fragment should fail startup when service discovery is on" {
      ["localhost:8080?x", "localhost:8080#f"].forEach { prefix ->
        shouldThrow<ConfigLoadException> {
          failOnInvalidConfig(embedded = true) {
            proxyOptionsFromConfig("proxy.service.discovery.targetPrefix = \"$prefix\"", extraArgs = ["--sd_enabled"])
          }
        }.message shouldStartWith "Invalid configuration: sdTargetPrefix '$prefix'"
      }
    }

    "an empty sdPath should be accepted while service discovery stays disabled" {
      // The guard is gated on sdEnabled, so a blank path is harmless until the endpoint is turned on.
      val options = proxyOptionsFromConfig("""proxy.service.discovery.path = "" """)
      options.sdEnabled.shouldBeFalse()
      options.sdPath shouldBe ""
    }

    "a non-positive scrapeRequestTimeoutSecs should be rejected" {
      val exception =
        shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.internal.scrapeRequestTimeoutSecs=0"]) }
      exception.message shouldContain "scrapeRequestTimeoutSecs"
    }

    "proxyAgentPort above 65535 should be rejected" {
      val exception = shouldThrow<IllegalArgumentException> { proxyOptions(["--agent_port", "70000"]) }
      exception.message shouldContain "proxyAgentPort"
    }

    "the shared token should lose the line breaks at its end" {
      proxyOptions(["--agent_token", "tok-3n7\r\n"]).agentToken shouldBe "tok-3n7"
      proxyOptions(["-Dproxy.agentToken=tok-3n7\n"]).agentToken shouldBe "tok-3n7"
    }

    // Empty, which it would be without them, means that the proxy asks agents for no token
    "a shared token of line breaks alone should fail startup, never open the agent port" {
      ["\n", "\r\n", "\n\n"].forEach { token ->
        shouldThrow<IllegalArgumentException> { proxyOptions(["--agent_token", token]) }.message shouldStartWith
          "proxy.agentToken (--agent_token, AGENT_TOKEN) holds nothing but a line break"
      }
      proxyOptions([]).agentToken shouldBe ""
    }

    "a shared token no gRPC header can carry should fail startup, named and not shown" {
      val message =
        shouldThrow<IllegalArgumentException> { proxyOptions(["--agent_token", "tok\n3n7"]) }.message.orEmpty()
      message shouldStartWith "proxy.agentToken (--agent_token, AGENT_TOKEN) has a character a gRPC header can't carry"
      message shouldNotContain "3n7"
    }

    // The startup "agent gRPC port is unauthenticated" warning predates per-agent identities. Left
    // guarded on only the legacy token and mTLS, it fires for a proxy.auth-only config — the very
    // setup the docs recommend — training operators to ignore a security-critical warning.

    "the agent port counts as unauthenticated with no token, no identities and no mutual TLS" {
      ProxyOptions.isAgentPortUnauthenticated(
        agentToken = "",
        authIdentityCount = 0,
        isTlsEnabled = false,
        hasTrustCertCollection = false,
      ).shouldBeTrue()
    }

    "per-agent identities alone authenticate the agent port" {
      ProxyOptions.isAgentPortUnauthenticated(
        agentToken = "",
        authIdentityCount = 1,
        isTlsEnabled = false,
        hasTrustCertCollection = false,
      ).shouldBeFalse()
    }

    "a legacy agent token alone authenticates the agent port" {
      ProxyOptions.isAgentPortUnauthenticated(
        agentToken = "tok",
        authIdentityCount = 0,
        isTlsEnabled = false,
        hasTrustCertCollection = false,
      ).shouldBeFalse()
    }

    "mutual TLS alone authenticates the agent port" {
      ProxyOptions.isAgentPortUnauthenticated(
        agentToken = "",
        authIdentityCount = 0,
        isTlsEnabled = true,
        hasTrustCertCollection = true,
      ).shouldBeFalse()
    }

    // The gRPC server uses TLS only when both a certificate and a key are set. A trust store on its own leaves
    // the port in plaintext with no client-certificate check, so it must not silence the warning.
    "a trust store without TLS enabled does not authenticate the agent port" {
      ProxyOptions.isAgentPortUnauthenticated(
        agentToken = "",
        authIdentityCount = 0,
        isTlsEnabled = false,
        hasTrustCertCollection = true,
      ).shouldBeTrue()
    }

    // Server-only TLS encrypts the channel but does not check who the agent is.
    "server-only TLS does not authenticate the agent port" {
      ProxyOptions.isAgentPortUnauthenticated(
        agentToken = "",
        authIdentityCount = 0,
        isTlsEnabled = true,
        hasTrustCertCollection = false,
      ).shouldBeTrue()
    }

    // Tokens and identities authenticate agents, but without TLS the tokens cross the network in plaintext, where
    // anyone who can observe the traffic can capture and replay them.

    "agent tokens are sent in cleartext when a token is configured without TLS" {
      ProxyOptions.areAgentTokensSentInCleartext(agentToken = "tok", authIdentityCount = 0, isTlsEnabled = false)
        .shouldBeTrue()
    }

    "agent tokens are sent in cleartext when identities are configured without TLS" {
      ProxyOptions.areAgentTokensSentInCleartext(agentToken = "", authIdentityCount = 1, isTlsEnabled = false)
        .shouldBeTrue()
    }

    "agent tokens are not sent in cleartext when TLS is enabled" {
      ProxyOptions.areAgentTokensSentInCleartext(agentToken = "tok", authIdentityCount = 1, isTlsEnabled = true)
        .shouldBeFalse()
    }

    "nothing is sent in cleartext when no tokens are configured" {
      ProxyOptions.areAgentTokensSentInCleartext(agentToken = "", authIdentityCount = 0, isTlsEnabled = false)
        .shouldBeFalse()
    }

    // Without the transport filter, agents that share an identity can name one another's agent IDs (December 4 audit,
    // #32).
    "agents are unisolated with the transport filter off and fewer than two identities" {
      ProxyOptions.areAgentsUnisolated(transportFilterDisabled = true, authIdentityCount = 0).shouldBeTrue()
      ProxyOptions.areAgentsUnisolated(transportFilterDisabled = true, authIdentityCount = 1).shouldBeTrue()
    }

    "agents are isolated with two or more identities, or with the transport filter on" {
      ProxyOptions.areAgentsUnisolated(transportFilterDisabled = true, authIdentityCount = 2).shouldBeFalse()
      ProxyOptions.areAgentsUnisolated(transportFilterDisabled = false, authIdentityCount = 0).shouldBeFalse()
    }

    // The charts' way to keep proxy.auth tokens out of a ConfigMap is to substitute each from an environment variable
    // set from a Secret (October #27). The test's environment can't be set in-process, so HOME stands in for one.
    "a proxy.auth token should be substituted from an environment variable" {
      val home = System.getenv("HOME").shouldNotBeNull()
      val options =
        proxyOptionsFromConfig(
          $$"""
          proxy.auth = [
            { name = "team-a", token = ${HOME}, paths = ["team_a_*"] }
          ]
          """,
        )
      options.configVals.proxy.auth.single().token shouldBe home
    }

    // A non-positive limit would refuse every scrape.
    "maxInFlightScrapeRequests of 0 should be rejected" {
      val exception = shouldThrow<IllegalArgumentException> {
        proxyOptions(["-Dproxy.internal.maxInFlightScrapeRequests=0"])
      }
      exception.message shouldContain "maxInFlightScrapeRequests"
    }

    // Each agent's queue is capped at twice this value, so 0 answered every scrape with 503 agent_backlog_full.
    "scrapeRequestBacklogUnhealthySize of 0 should be rejected" {
      val exception = shouldThrow<IllegalArgumentException> {
        proxyOptions(["-Dproxy.internal.scrapeRequestBacklogUnhealthySize=0"])
      }
      exception.message shouldContain "scrapeRequestBacklogUnhealthySize"
    }

    // A fixed 25 sat far below the in-flight limit, so readiness flapped under ordinary load (October #2).
    "the scrape and chunk map thresholds should default to 80% of maxInFlightScrapeRequests" {
      proxyOptions([]).apply {
        scrapeRequestMapUnhealthySize shouldBe 800
        chunkContextMapUnhealthySize shouldBe 800
      }
      proxyOptions(["-Dproxy.internal.maxInFlightScrapeRequests=101"]).apply {
        scrapeRequestMapUnhealthySize shouldBe 81
        chunkContextMapUnhealthySize shouldBe 81
      }
      proxyOptions(["-Dproxy.internal.maxInFlightScrapeRequests=1"]).scrapeRequestMapUnhealthySize shouldBe 1
    }

    "a configured scrape or chunk map threshold should be kept" {
      proxyOptions(
        [
          "-Dproxy.internal.scrapeRequestMapUnhealthySize=25",
          "-Dproxy.internal.chunkContextMapUnhealthySize=1000",
        ],
      ).apply {
        scrapeRequestMapUnhealthySize shouldBe 25
        chunkContextMapUnhealthySize shouldBe 1000
      }
    }

    // The scrape map never holds more than maxInFlightScrapeRequests, so a threshold above it could never trip.
    "a scrape or chunk map threshold above maxInFlightScrapeRequests, or negative, should be rejected" {
      ["scrapeRequestMapUnhealthySize", "chunkContextMapUnhealthySize"].forEach { name ->
        [1001, -1].forEach { value ->
          shouldThrow<IllegalArgumentException> {
            proxyOptions(["-Dproxy.internal.$name=$value"])
          }.message shouldContain name
        }
      }
    }

    // Generous safety nets, not quotas: about 40x the largest path count the harness registers per agent, a path far
    // longer than a single URL segment needs, and more label JSON than a target's labels plausibly take.
    "path limits should default to 20000 paths per agent and 512-character paths" {
      val internal = proxyOptions([]).configVals.proxy.internal
      internal.maxPathsPerAgent shouldBe 20_000
      internal.maxPathLength shouldBe 512
      internal.maxLabelsSizeBytes shouldBe 8_192
    }

    // 0 turns a limit off; only a negative value is meaningless.
    "a negative path limit should be rejected" {
      for (key in ["maxPathsPerAgent", "maxPathLength", "maxLabelsSizeBytes"]) {
        val exception = shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.internal.$key=-1"]) }
        exception.message shouldContain key
      }
      proxyOptions(["-Dproxy.internal.maxPathsPerAgent=0"]).configVals.proxy.internal.maxPathsPerAgent shouldBe 0
    }

    // October #23: an agent's name, host name, and launch ID are shown, not used, but repeated for every path it
    // serves. 256 characters is more than a DNS host name (253) and far more than a launch ID (15); real failover lists
    // have a handful of entries.
    "agent field limits should default to 256 characters and 16 proxy endpoints" {
      val internal = proxyOptions([]).configVals.proxy.internal
      internal.maxAgentFieldLength shouldBe 256
      internal.maxAgentProxyEndpoints shouldBe 16
    }

    // 0 turns a limit off, as for the path limits; only a negative value is meaningless.
    "a negative agent field limit should be rejected" {
      for (key in ["maxAgentFieldLength", "maxAgentProxyEndpoints"]) {
        val exception = shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.internal.$key=-1"]) }
        exception.message shouldContain key
      }
      val unlimited =
        proxyOptions(["-Dproxy.internal.maxAgentFieldLength=0", "-Dproxy.internal.maxAgentProxyEndpoints=0"])
          .configVals.proxy.internal
      unlimited.maxAgentFieldLength shouldBe 0
      unlimited.maxAgentProxyEndpoints shouldBe 0
    }

    // November #12: a registered path's target URL was stored whole, bounded only by gRPC's 4 MiB message limit. The
    // agent redacts its query values before sending it, so a real one is far shorter than 2048 characters.
    "the target URL limit should default to 2048 characters, accept 0 for unlimited, and reject a negative value" {
      proxyOptions([]).configVals.proxy.internal.maxTargetUrlLength shouldBe 2048
      proxyOptions(["-Dproxy.internal.maxTargetUrlLength=0"]).configVals.proxy.internal.maxTargetUrlLength shouldBe 0
      val exception =
        shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.internal.maxTargetUrlLength=-1"]) }
      exception.message shouldContain "maxTargetUrlLength"
    }

    // November #17: with the transport filter disabled every connect creates an agent context, with no limit. Every
    // agent shares one identity with agent auth off, so the default leaves room for a large fleet behind one nginx.
    "the agents-per-identity limit should default to 10000, accept 0 for unlimited, and reject a negative value" {
      proxyOptions([]).configVals.proxy.internal.maxAgentsPerIdentity shouldBe 10_000
      val unlimited = proxyOptions(["-Dproxy.internal.maxAgentsPerIdentity=0"]).configVals.proxy.internal
      unlimited.maxAgentsPerIdentity shouldBe 0
      val exception =
        shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.internal.maxAgentsPerIdentity=-1"]) }
      exception.message shouldContain "maxAgentsPerIdentity"
    }

    // maxPathsPerAgent bounds one connection, and an identity may open any number. Every agent shares one identity with
    // agent auth off, so the default leaves room for a large fleet's paths; a path's labels rarely number more than a
    // handful.
    "the paths-per-identity and labels-per-path limits should default to 100000 and 64, and accept 0 for unlimited" {
      val internal = proxyOptions([]).configVals.proxy.internal
      internal.maxPathsPerIdentity shouldBe 100_000
      internal.maxLabelsPerPath shouldBe 64
      val unlimited =
        proxyOptions(["-Dproxy.internal.maxPathsPerIdentity=0", "-Dproxy.internal.maxLabelsPerPath=0"])
          .configVals.proxy.internal
      unlimited.maxPathsPerIdentity shouldBe 0
      unlimited.maxLabelsPerPath shouldBe 0
    }

    "a negative paths-per-identity or labels-per-path limit should be rejected" {
      for (key in ["maxPathsPerIdentity", "maxLabelsPerPath"]) {
        val exception = shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.internal.$key=-1"]) }
        exception.message shouldContain key
      }
    }

    // A reverse proxy whose idle timeout is at or under the default needs a shorter interval; 0 turns keepalives off.
    "the stream keepalive should default to 30 seconds, accept 0 for off, and reject a negative value" {
      proxyOptions([]).configVals.proxy.internal.streamKeepAliveSecs shouldBe 30
      val off = proxyOptions(["-Dproxy.internal.streamKeepAliveSecs=0"]).configVals.proxy.internal
      off.streamKeepAliveSecs shouldBe 0
      val exception =
        shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.internal.streamKeepAliveSecs=-1"]) }
      exception.message shouldContain "streamKeepAliveSecs"
    }

    // 0, the default, derives each path budget from the heap (PathBytes.budgets); a negative one is a mistake.
    "the path budgets should default to 0, from the heap, and reject a negative value" {
      val internal = proxyOptions([]).configVals.proxy.internal
      internal.maxPathMBytes shouldBe 0
      internal.maxPathMBytesPerIdentity shouldBe 0
      ["maxPathMBytes", "maxPathMBytesPerIdentity"].forEach { key ->
        val exception = shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.internal.$key=-1"]) }
        exception.message shouldContain "internal.$key must be >= 0"
      }
      proxyOptions(["-Dproxy.internal.maxPathMBytes=64"]).configVals.proxy.internal.maxPathMBytes shouldBe 64
    }

    // 0, the default, derives the in-flight result budgets from the heap (ResultBytes.of) and one identity's in-flight
    // share from maxInFlightScrapeRequests (ScrapeRequestManager.perIdentityLimit); a negative one is a mistake.
    "the in-flight shares and budgets should default to 0, derived, and reject a negative value" {
      val keys =
        ["maxInFlightScrapeRequestsPerIdentity", "maxInFlightResultMBytes", "maxInFlightResultMBytesPerIdentity"]
      val internal = proxyOptions([]).configVals.proxy.internal
      internal.maxInFlightScrapeRequestsPerIdentity shouldBe 0
      internal.maxInFlightResultMBytes shouldBe 0
      internal.maxInFlightResultMBytesPerIdentity shouldBe 0
      keys.forEach { key ->
        val exception = shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.internal.$key=-1"]) }
        exception.message shouldContain "internal.$key must be >= 0"
      }
    }

    // Each scrape of a consolidated path goes to every agent on it; 0 turns the limit off.
    "the agents-per-path limit should default to 100, accept 0 for unlimited, and reject a negative value" {
      proxyOptions([]).configVals.proxy.internal.maxAgentsPerPath shouldBe 100
      proxyOptions(["-Dproxy.internal.maxAgentsPerPath=0"]).configVals.proxy.internal.maxAgentsPerPath shouldBe 0
      val exception =
        shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.internal.maxAgentsPerPath=-1"]) }
      exception.message shouldContain "maxAgentsPerPath"
    }

    // 0 tells the agents waiting on a path the moment it's free.
    "the freed path notice delay should default to 30 seconds, accept 0 for none, and reject a negative value" {
      proxyOptions([]).configVals.proxy.internal.freedPathNoticeDelaySecs shouldBe 30
      proxyOptions(["-Dproxy.internal.freedPathNoticeDelaySecs=0"])
        .configVals.proxy.internal.freedPathNoticeDelaySecs shouldBe 0
      val exception =
        shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.internal.freedPathNoticeDelaySecs=-1"]) }
      exception.message shouldContain "internal.freedPathNoticeDelaySecs must be >= 0"
    }

    // A blank bind address would fail only when the scrape server starts, with an opaque Ktor error.
    "a blank proxy.http.host should be rejected" {
      val exception = shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.http.host="]) }
      exception.message shouldContain "http.host"
    }

    // CIO's response writer waits idleTimeoutSecs for each response, the first as soon as a connection opens, so with 0
    // or a negative value it closed every scrape connection unanswered while the proxy looked healthy. Only -1, for the
    // 45s default, and a positive value work (November #1).
    "an http.idleTimeoutSecs of 0, or a negative value other than -1, should be rejected" {
      [0, -2].forEach { secs ->
        shouldThrow<IllegalArgumentException> { proxyOptions(["-Dproxy.http.idleTimeoutSecs=$secs"]) }
          .message shouldContain "http.idleTimeoutSecs"
      }
    }

    "an http.idleTimeoutSecs of -1 or a positive value should be accepted" {
      [-1, 90].forEach { secs ->
        proxyOptions(["-Dproxy.http.idleTimeoutSecs=$secs"]).configVals.proxy.http.idleTimeoutSecs shouldBe secs
      }
    }

    // Config-only, and failOnInvalidConfig is how a standalone proxy reports it: one Invalid configuration line.
    "an http.idleTimeoutSecs of 0 in the config should fail startup, naming the setting" {
      shouldThrow<ConfigLoadException> {
        failOnInvalidConfig(embedded = true) { proxyOptionsFromConfig("proxy.http.idleTimeoutSecs = 0") }
      }.message shouldStartWith "Invalid configuration: http.idleTimeoutSecs"
    }

    // ==================== Blitz Path ====================

    // The scrape route drops every leading slash from a request's path (#416), and registration compares a path's key,
    // which has none, so a blitz path configured as "/mu-....txt" was never answered and never reserved. It is kept in
    // that key form however it was written, with blitz on or off, and logged in it while blitz is on.
    "a blitz path should be kept without its leading slashes, and logged while blitz is on" {
      ["mu-test.txt", "/mu-test.txt", "//mu-test.txt"].forEach { path ->
        [true, false].forEach { enabled ->
          captureLogs<ProxyOptions>(Level.INFO) {
            val args = ["-Dproxy.internal.blitz.enabled=$enabled", "-Dproxy.internal.blitz.path=$path"]
            proxyOptions(args).blitzPath shouldBe "mu-test.txt"
          }.map { it.formattedMessage }.filter { it.startsWith("internal.blitz") } shouldBe
            listOfNotNull("internal.blitz.path: mu-test.txt".takeIf { enabled })
        }
      }
      proxyOptions([]).blitzPath shouldBe "mu-dd4bffbb-ff2e9926-5a80952c-1c6cb64d.txt"
    }

    // "/" alone, or a blank path, leaves nothing the scrape route can be asked for, and the route serves one path
    // segment, so it can't be asked for "a/b" either. With blitz on each fails startup, which failOnInvalidConfig
    // reports for a standalone proxy as one Invalid configuration line. With blitz off it is harmless, as an empty
    // sdPath is.
    "a blitz path the scrape route can't be asked for should fail startup while blitz is on, and only then" {
      val (noPath, oneSegment) = "names no path" to "must be one path segment"
      ["/" to noPath, "//" to noPath, "" to noPath, " " to noPath, "a/b" to oneSegment, "/a/b" to oneSegment]
        .forEach { (path, problem) ->
          shouldThrow<ConfigLoadException> {
            failOnInvalidConfig(embedded = true) {
              proxyOptionsFromConfig("proxy.internal.blitz { enabled = true, path = \"$path\" }")
            }
          }.message shouldBe "Invalid configuration: internal.blitz.path $problem: '$path'"
          proxyOptionsFromConfig("proxy.internal.blitz.path = \"$path\"").blitzPath shouldBe path.trimStart('/')
        }
    }

    // ==================== Parse-only Options ====================

    // Proxy.main first builds parse-only options, just to handle -u and -v before the banner is logged. That pass must
    // not load or check the config: the options built next do, and assignConfigVals() logs every setting, so doing it
    // here too would log them all twice, the first time ahead of the banner.
    "parse-only options should not validate the settings" {
      val args = arrayOf("--port", "0")

      shouldThrow<IllegalArgumentException> { ProxyOptions(args) }
      shouldNotThrowAny { ProxyOptions(args, parseOnly = true) }
    }
  }
}
