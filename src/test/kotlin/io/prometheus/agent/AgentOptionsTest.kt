@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import ch.qos.logback.classic.Level
import com.typesafe.config.ConfigException
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigValueFactory
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.prometheus.agent.AgentOptions.Companion.DEFAULT_GRPC_PORT
import io.prometheus.common.ConfigLoadException
import io.prometheus.common.EnvVars.PROXY_HOSTNAME
import io.prometheus.common.TestCerts
import io.prometheus.common.Utils.HostPort
import io.prometheus.common.Utils.parseEndpointList
import io.prometheus.common.withLogLevelsRestored
import io.prometheus.common.agentOptions
import io.prometheus.common.agentOptionsFromConfig
import io.prometheus.common.captureLogs
import io.prometheus.common.levelsOf
import io.prometheus.common.shouldBeRejected
import io.prometheus.common.testConfigVals
import java.io.File

@Suppress("LargeClass")
class AgentOptionsTest : StringSpec() {
  init {
    // An embedded agent shares the host application's logging, so its logLevel sets only the io.prometheus loggers.
    // It set the root logger's level, so agent.logLevel = "warn" also silenced the host's own INFO logs.
    "an embedded agent's logLevel should set the io.prometheus loggers and leave the root logger alone" {
      withLogLevelsRestored { root, project ->
        root.level = Level.INFO
        project.level = null

        agentOptions(["--log_level", "warn"], exitOnMissingConfig = false)

        root.level shouldBe Level.INFO
        project.level shouldBe Level.WARN
      }
    }

    // ==================== Default Value Tests ====================

    "proxyHostname should be settable via command line" {
      val options = agentOptions(["--name", "test", "--proxy", "myhost:1234"], false)
      options.proxyHostname shouldBe "myhost:1234"
    }

    "default agentName should be overridable via command line" {
      val options = agentOptions(["--name", "custom-agent", "--proxy", "host"], false)
      options.agentName shouldBe "custom-agent"
    }

    "consolidated should default to false" {
      val options = agentOptions(["--name", "test", "--proxy", "host"], false)
      options.consolidated.shouldBeFalse()
    }

    "consolidated should be settable via command line" {
      val options = agentOptions(["--name", "test", "--proxy", "host", "-o"], false)
      options.consolidated.shouldBeTrue()
    }

    // ==================== Scrape Configuration Tests ====================

    "scrapeTimeoutSecs should be settable via command line" {
      val options = agentOptions(["--name", "test", "--proxy", "host", "--timeout", "45"], false)
      options.scrapeTimeoutSecs shouldBe 45
    }

    // A non-positive scrapeTimeoutSecs makes withTimeout() cancel every scrape immediately, so it must
    // fail fast at startup like the other numeric options (chunk, retries, client_timeout, etc.).
    "scrapeTimeoutSecs of 0 should be rejected" {
      val exception = shouldBeRejected {
        agentOptions(["--name", "test", "--proxy", "host", "--timeout", "0"], false)
      }
      exception.message shouldContain "scrapeTimeoutSecs"
    }

    "negative scrapeTimeoutSecs from config should be rejected" {
      shouldBeRejected {
        agentOptions(["--name", "test", "--proxy", "host", "-Dagent.scrapeTimeoutSecs=-5"], false)
      }
    }

    "adminHost and metricsHost should default to every interface and be settable from the command line and config" {
      agentOptions(["--name", "test", "--proxy", "host"], false).run {
        adminHost shouldBe "0.0.0.0"
        metricsHost shouldBe "0.0.0.0"
      }
      agentOptions(["--name", "test", "--proxy", "host", "--admin_host", "127.0.0.1", "--metrics_host", "::1"], false)
        .run {
          adminHost shouldBe "127.0.0.1"
          metricsHost shouldBe "::1"
        }
      agentOptions(
        ["--name", "test", "--proxy", "host", "-Dagent.admin.host=10.0.0.1", "-Dagent.metrics.host=10.0.0.2"],
        false,
      ).run {
        adminHost shouldBe "10.0.0.1"
        metricsHost shouldBe "10.0.0.2"
      }
    }

    "scrapeMaxRetries should be settable via command line" {
      val options = agentOptions(["--name", "test", "--proxy", "host", "--max_retries", "3"], false)
      options.scrapeMaxRetries shouldBe 3
    }

    // ==================== Chunk and Gzip Tests ====================

    // Item 16: --chunk now binds the KB-unit input field; chunkContentSizeBytes is derived once.
    "chunkContentSizeKbs should hold the raw --chunk input and chunkContentSizeBytes its KB*1024 value" {
      val options = agentOptions(["--name", "test", "--proxy", "host", "--chunk", "64"], false)
      options.chunkContentSizeKbs shouldBe 64
      options.chunkContentSizeBytes shouldBe 64 * 1024
    }

    "minGzipSizeBytes should be settable via command line" {
      val options = agentOptions(["--name", "test", "--proxy", "host", "--gzip", "2048"], false)
      options.minGzipSizeBytes shouldBe 2048
    }

    // ==================== HTTP Client Tests ====================

    "trustAllX509Certificates should default to false" {
      val options = agentOptions(["--name", "test", "--proxy", "host"], false)
      options.trustAllX509Certificates.shouldBeFalse()
    }

    "trustAllX509Certificates should be settable via command line" {
      val options = agentOptions(["--name", "test", "--proxy", "host", "--trust_all_x509"], false)
      options.trustAllX509Certificates.shouldBeTrue()
    }

    "httpsTrustStorePath and password should default to empty" {
      val options = agentOptions(["--name", "test", "--proxy", "host"], false)
      options.httpsTrustStorePath shouldBe ""
      options.httpsTrustStorePassword shouldBe ""
    }

    "httpsTrustStorePath and password should be settable via command line" {
      val args =
        [
          "--name",
          "test",
          "--proxy",
          "host",
          "--https_truststore",
          "/etc/agent/truststore.jks",
          "--https_truststore_password",
          "s3cr3t",
        ]
      val options = agentOptions(args, false)
      options.httpsTrustStorePath shouldBe "/etc/agent/truststore.jks"
      options.httpsTrustStorePassword shouldBe "s3cr3t"
    }

    // Trusting all trusts every chain, so a trust store set beside it takes no effect
    // (AgentHttpService.resolveHttpsTrustManager), which the agent warns about as it starts.
    "a trust store set beside trustAllX509Certificates should be warned about as ignored, and not otherwise" {
      fun ignoredWarnings(vararg args: String) =
        captureLogs<AgentOptions> { agentOptions(["--name", "test", "--proxy", "host"] + args.toList(), false) }
          .levelsOf("http.trustStorePath is ignored because trustAllX509Certificates is enabled")

      ignoredWarnings("--trust_all_x509", "--https_truststore", "/etc/agent/truststore.jks") shouldBe [Level.WARN]
      ignoredWarnings("--https_truststore", "/etc/agent/truststore.jks").shouldBeEmpty()
      ignoredWarnings("--trust_all_x509").shouldBeEmpty()
    }

    // The value config/config.conf documents
    "maxConcurrentHttpClients should default to 1" {
      val options = agentOptions(["--name", "test", "--proxy", "host"], false)
      options.maxConcurrentHttpClients shouldBe 1
    }

    // ==================== Cache Settings Tests ====================

    // The values config/config.conf documents for agent.http.clientCache
    "the client cache settings should default to their documented values" {
      agentOptions(["--name", "test", "--proxy", "host"], false).run {
        [maxCacheSize, maxCacheAgeMins, maxCacheIdleMins, cacheCleanupIntervalMins] shouldBe [100, 30, 10, 5]
      }
    }

    // ==================== gRPC Settings Tests ====================

    "keepAliveWithoutCalls should default to false" {
      val options = agentOptions(["--name", "test", "--proxy", "host"], false)
      options.keepAliveWithoutCalls.shouldBeFalse()
    }

    "keepAliveWithoutCalls should be settable via command line" {
      val options = agentOptions(
        ["--name", "test", "--proxy", "host", "--keepalive_without_calls"],
        false,
      )
      options.keepAliveWithoutCalls.shouldBeTrue()
    }

    // The value config/config.conf documents
    "unaryDeadlineSecs should default to 30" {
      val options = agentOptions(["--name", "test", "--proxy", "host"], false)
      options.unaryDeadlineSecs shouldBe 30
    }

    "unaryDeadlineSecs should be settable via command line" {
      val options = agentOptions(
        ["--name", "test", "--proxy", "host", "--unary_deadline_secs", "60"],
        false,
      )
      options.unaryDeadlineSecs shouldBe 60
    }

    // ==================== Constructor Variants ====================

    "list constructor should work" {
      val options = agentOptions(["--name", "test", "--proxy", "host"], false)
      options.agentName shouldBe "test"
    }

    "configVals should hold the config's values after construction" {
      val options = agentOptions(["--proxy", "host", "-Dagent.name=from-config"], false)
      options.configVals.agent.name shouldBe "from-config"
    }

    // ==================== Override Authority Tests ====================

    "overrideAuthority should default to empty" {
      val options = agentOptions(["--name", "test", "--proxy", "host"], false)
      options.overrideAuthority shouldBe ""
    }

    "overrideAuthority should be settable via command line" {
      val options = agentOptions(
        ["--name", "test", "--proxy", "host", "--override", "my-authority"],
        false,
      )
      options.overrideAuthority shouldBe "my-authority"
    }

    // ==================== CLI Args for HTTP Client and Cache ====================

    "maxConcurrentHttpClients should be settable via command line" {
      val options = agentOptions(
        ["--name", "test", "--proxy", "host", "--max_concurrent_clients", "25"],
        false,
      )
      options.maxConcurrentHttpClients shouldBe 25
    }

    "maxCacheSize should be settable via command line" {
      val options = agentOptions(
        ["--name", "test", "--proxy", "host", "--max_cache_size", "200"],
        false,
      )
      options.maxCacheSize shouldBe 200
    }

    "maxCacheAgeMins should be settable via command line" {
      val options = agentOptions(
        ["--name", "test", "--proxy", "host", "--max_cache_age_mins", "60"],
        false,
      )
      options.maxCacheAgeMins shouldBe 60
    }

    "maxCacheIdleMins should be settable via command line" {
      val options = agentOptions(
        ["--name", "test", "--proxy", "host", "--max_cache_idle_mins", "20"],
        false,
      )
      options.maxCacheIdleMins shouldBe 20
    }

    "cacheCleanupIntervalMins should be settable via command line" {
      val options = agentOptions(
        ["--name", "test", "--proxy", "host", "--cache_cleanup_interval_mins", "15"],
        false,
      )
      options.cacheCleanupIntervalMins shouldBe 15
    }

    // ==================== Validation Tests ====================

    // Finding 11: config values used in arithmetic/capacity must be validated. reconnectPauseSecs feeds
    // RateLimiter.create(1.0 / reconnectPauseSecs) (0 -> infinite rate), scrapeRequestBacklogUnhealthySize
    // is the backlog that marks the agent unhealthy (0 -> always unhealthy), and a negative minGzipSizeBytes
    // would gzip everything.
    "Finding 11: reconnectPauseSecs of 0 should be rejected" {
      shouldBeRejected {
        agentOptions(["--name", "test", "--proxy", "host", "-Dagent.internal.reconnectPauseSecs=0"], false)
      }
    }

    "rejectedPathRetrySecs of 0 should be rejected" {
      shouldBeRejected {
        agentOptions(["--name", "test", "--proxy", "host", "-Dagent.internal.rejectedPathRetrySecs=0"], false)
      }
    }

    "rejectedPathRetryMaxSecs of 0 should be rejected" {
      shouldBeRejected {
        agentOptions(["--name", "test", "--proxy", "host", "-Dagent.internal.rejectedPathRetryMaxSecs=0"], false)
      }
    }

    "Finding 11: scrapeRequestBacklogUnhealthySize of 0 should be rejected" {
      shouldBeRejected {
        agentOptions(
          ["--name", "test", "--proxy", "host", "-Dagent.internal.scrapeRequestBacklogUnhealthySize=0"],
          false,
        )
      }
    }

    // heartbeatCheckPauseMillis is the poll interval of the keepalive loops in Agent.sendHeartBeats and
    // Agent.awaitDisconnectWithoutHeartBeat. delay() returns immediately for a non-positive duration, so 0 spins
    // either loop without ever suspending or reaching a cancellation check, pinning an IO thread for the connection's
    // lifetime.
    // Same hazard the discovery.reconcileIntervalSecs guard below already covers.
    "heartbeatCheckPauseMillis of 0 should be rejected" {
      shouldBeRejected {
        agentOptions(["--name", "test", "--proxy", "host", "-Dagent.internal.heartbeatCheckPauseMillis=0"], false)
      }
    }

    "a Zipkin sample rate it can't keep should be rejected, and 0 and 0.01 to 1 taken" {
      ["-0.5", "0.005", "1.5"].forEach { rate ->
        shouldBeRejected {
          agentOptions(["--name", "test", "--proxy", "host", "-Dagent.internal.zipkin.sampleRate=$rate"], false)
        }
      }
      ["0", "0.01", "1"].forEach { rate ->
        agentOptions(["--name", "test", "--proxy", "host", "-Dagent.internal.zipkin.sampleRate=$rate"], false)
          .configVals.agent.internal.zipkin.sampleRate shouldBe rate.toDouble()
      }
    }

    // Brave refuses an empty name, but only as tracing is built, on the first call, so the agent started and then never
    // connected, at a sample rate of 0 too. With tracing off the name isn't used, and Brave takes a blank one.
    "an empty Zipkin service name should be rejected while tracing is on, and taken while it's off" {
      val tracing = ["--name", "test", "--proxy", "host", "-Dagent.internal.zipkin.enabled=true"]
      val unnamed = "-Dagent.internal.zipkin.serviceName="
      [tracing + unnamed, tracing + unnamed + "-Dagent.internal.zipkin.sampleRate=0"].forEach { args ->
        shouldBeRejected { agentOptions(args, false) }.message shouldContain
          "agent.internal.zipkin.serviceName must not be empty while tracing is on"
      }
      val accepted = [tracing.dropLast(1) + unnamed to "", tracing + "$unnamed " to " ", tracing to "prometheus-agent"]
      accepted.forEach { (args, name) ->
        agentOptions(args, false).configVals.agent.internal.zipkin.serviceName shouldBe name
      }
    }

    "heartbeatCheckPauseMillis of -1 should be rejected" {
      shouldBeRejected {
        agentOptions(["--name", "test", "--proxy", "host", "-Dagent.internal.heartbeatCheckPauseMillis=-1"], false)
      }
    }

    "Finding 11: a negative minGzipSizeBytes from config should be rejected" {
      shouldBeRejected {
        agentOptions(["--name", "test", "--proxy", "host", "-Dagent.minGzipSizeBytes=-5"], false)
      }
    }

    // -1 is the unset sentinel for --gzip (AgentOptions declares `var minGzipSizeBytes = -1` and
    // substitutes the env/config value when it is still -1), so it is the one negative value whose
    // behavior differs by route: the flag resolves to the config default, while the same number
    // supplied as config is a real value and fails the require. Pin both so a refactor that drops the
    // sentinel breaks a test instead of breaking deployments that pass -1 explicitly.
    "minGzipSizeBytes of -1 via --gzip should resolve to the config default" {
      val options = agentOptions(["--name", "test", "--proxy", "host", "--gzip", "-1"], false)
      options.minGzipSizeBytes shouldBe 512
    }

    "minGzipSizeBytes of -1 from config should be rejected" {
      shouldBeRejected {
        agentOptions(["--name", "test", "--proxy", "host", "-Dagent.minGzipSizeBytes=-1"], false)
      }
    }

    "Finding 11: minGzipSizeBytes of 0 should be accepted (gzip every non-empty payload)" {
      val options = agentOptions(["--name", "test", "--proxy", "host", "-Dagent.minGzipSizeBytes=0"], false)
      options.minGzipSizeBytes shouldBe 0
    }

    "maxConcurrentHttpClients of 0 should be rejected" {
      shouldBeRejected {
        agentOptions(
          ["--name", "test", "--proxy", "host", "--max_concurrent_clients", "0"],
          false,
        )
      }
    }

    "a deprecated client timeout should still be read, with a warning only when it's set" {
      @Suppress("DEPRECATION") // httpClientTimeoutSecs, kept for callers that read it
      fun warned(
        config: String,
        vararg args: String,
      ): Pair<List<String>, Int> {
        lateinit var options: AgentOptions
        val warnings =
          captureLogs<AgentOptions> { options = agentOptionsFromConfig(config, extraArgs = args.toList()) }
            .filter { it.level == Level.WARN && "is deprecated and has no effect" in it.formattedMessage }
            .map { it.formattedMessage.substringBefore(" is deprecated") }
        return warnings to options.httpClientTimeoutSecs
      }

      warned("") shouldBe (emptyList<String>() to 90)
      warned("", "--client_timeout_secs", "0") shouldBe (["agent.http.clientTimeoutSecs"] to 0)
      warned("", "-Dagent.http.clientTimeoutSecs=120") shouldBe (["agent.http.clientTimeoutSecs"] to 120)
      warned("agent.http.clientTimeoutSecs = 90") shouldBe (["agent.http.clientTimeoutSecs"] to 90)
      warned("agent.internal.cioTimeoutSecs = 30") shouldBe (["agent.internal.cioTimeoutSecs"] to 90)
    }

    // Bug #5: Cache validations used > 1 instead of > 0, rejecting the valid value of 1.
    // These tests verify that 1 is now accepted and 0 is still rejected.

    "maxCacheSize of 1 should be accepted" {
      val options = agentOptions(
        ["--name", "test", "--proxy", "host", "--max_cache_size", "1"],
        false,
      )
      options.maxCacheSize shouldBe 1
    }

    "maxCacheSize of 0 should be rejected" {
      shouldBeRejected {
        agentOptions(
          ["--name", "test", "--proxy", "host", "--max_cache_size", "0"],
          false,
        )
      }
    }

    "maxCacheAgeMins of 1 should be accepted" {
      val options = agentOptions(
        ["--name", "test", "--proxy", "host", "--max_cache_age_mins", "1"],
        false,
      )
      options.maxCacheAgeMins shouldBe 1
    }

    // Named by its config key, agent.http.clientCache.maxAgeMins, which the operator can find in the docs.
    "maxCacheAgeMins of 0 should be rejected, naming its config key" {
      shouldBeRejected {
        agentOptions(
          ["--name", "test", "--proxy", "host", "--max_cache_age_mins", "0"],
          false,
        )
      }.cause?.message shouldBe "http.clientCache.maxAgeMins must be > 0: 0"
    }

    "maxCacheIdleMins of 1 should be accepted" {
      val options = agentOptions(
        ["--name", "test", "--proxy", "host", "--max_cache_idle_mins", "1"],
        false,
      )
      options.maxCacheIdleMins shouldBe 1
    }

    // Named by its config key, agent.http.clientCache.maxIdleMins, which the operator can find in the docs.
    "maxCacheIdleMins of 0 should be rejected, naming its config key" {
      shouldBeRejected {
        agentOptions(
          ["--name", "test", "--proxy", "host", "--max_cache_idle_mins", "0"],
          false,
        )
      }.cause?.message shouldBe "http.clientCache.maxIdleMins must be > 0: 0"
    }

    "cacheCleanupIntervalMins of 1 should be accepted" {
      val options = agentOptions(
        ["--name", "test", "--proxy", "host", "--cache_cleanup_interval_mins", "1"],
        false,
      )
      options.cacheCleanupIntervalMins shouldBe 1
    }

    "cacheCleanupIntervalMins of 0 should be rejected" {
      shouldBeRejected {
        agentOptions(
          ["--name", "test", "--proxy", "host", "--cache_cleanup_interval_mins", "0"],
          false,
        )
      }
    }

    // ==================== Bug #9: chunkContentSizeBytes overflow protection ====================

    // Bug #9: The *= 1024 multiplication was applied unconditionally with no overflow
    // protection. For large KB values (e.g., 2097152), the multiplication overflows
    // Int.MAX_VALUE silently, producing a negative or incorrect value. The fix validates
    // the KB value is positive and checks for overflow before the conversion.

    "Bug #9: chunkContentSizeBytes of 1 KB should be accepted" {
      val options = agentOptions(
        ["--name", "test", "--proxy", "host", "--chunk", "1"],
        false,
      )
      options.chunkContentSizeBytes shouldBe 1024
    }

    // The proxy keeps gRPC's default 4 MiB inbound message limit, and a chunk -- or an unchunked payload below the gzip
    // threshold -- past it ends the agent's write stream, dropping every in-flight result on that connection. The
    // bound leaves 64 KiB of that 4 MiB for the rest of the message.
    "chunkContentSizeKbs at the gRPC message bound should be accepted" {
      val options = agentOptions(["--name", "test", "--proxy", "host", "--chunk", "$MAX_CHUNK_KBS"], false)
      options.chunkContentSizeBytes shouldBe MAX_CHUNK_KBS * 1024
    }

    "chunkContentSizeKbs past the gRPC message bound should be rejected" {
      val e =
        shouldBeRejected {
          agentOptions(["--name", "test", "--proxy", "host", "--chunk", "${MAX_CHUNK_KBS + 1}"], false)
        }
      e.message shouldContain "chunkContentSizeKbs"
    }

    "minGzipSizeBytes at the gRPC message bound should be accepted" {
      val options = agentOptions(["--name", "test", "--proxy", "host", "--gzip", "$MAX_PAYLOAD_BYTES"], false)
      options.minGzipSizeBytes shouldBe MAX_PAYLOAD_BYTES
    }

    "minGzipSizeBytes past the gRPC message bound should be rejected" {
      val e =
        shouldBeRejected {
          agentOptions(["--name", "test", "--proxy", "host", "--gzip", "${MAX_PAYLOAD_BYTES + 1}"], false)
        }
      e.message shouldContain "minGzipSizeBytes"
    }

    "Bug #9: chunkContentSizeBytes exceeding max safe KB should throw" {
      // Int.MAX_VALUE / 1024 + 1 = 2097152, which overflows when multiplied by 1024
      val overflowKb = (Int.MAX_VALUE / 1024 + 1).toString()
      shouldBeRejected {
        agentOptions(
          ["--name", "test", "--proxy", "host", "--chunk", overflowKb],
          false,
        )
      }
    }

    "Bug #9: chunkContentSizeBytes of 0 should throw" {
      shouldBeRejected {
        agentOptions(
          ["--name", "test", "--proxy", "host", "--chunk", "0"],
          false,
        )
      }
    }

    // ==================== Discovery and Content-Length Validation ====================
    // Both discovery guards fail fast at startup: an empty file path would silently discover nothing, and a
    // non-positive interval would turn the reconcile loop into a hot spin. They apply only once discovery
    // is enabled, so the default (disabled) config never trips them.

    // Discovery off is the default, so every guard below needs it switched on first.
    fun discoveryOptions(vararg extra: String) =
      agentOptions(["--name", "test", "--proxy", "host", "-Dagent.discovery.enabled=true"] + extra, false)

    "discovery enabled with an empty file path should be rejected" {
      // agent.discovery.file.path defaults to empty, so enabling discovery on its own is the misconfig.
      val exception = shouldBeRejected { discoveryOptions() }
      exception.message shouldContain "agent.discovery.file.path"
    }

    "discovery enabled with a non-positive reconcile interval should be rejected" {
      val exception =
        shouldBeRejected {
          discoveryOptions(DISCOVERY_FILE_ARG, "-Dagent.discovery.reconcileIntervalSecs=0")
        }
      exception.message shouldContain "reconcileIntervalSecs"
    }

    "discovery enabled with a file path and a positive interval should be accepted" {
      val options = discoveryOptions(DISCOVERY_FILE_ARG, "-Dagent.discovery.reconcileIntervalSecs=5")
      options.configVals.agent.discovery.file.path shouldBe "discovered.conf"
      options.configVals.agent.discovery.reconcileIntervalSecs shouldBe 5
    }

    // A non-positive cap would reject every scrape body, so it fails at startup like the other http limits.
    "maxContentLengthMBytes of 0 should be rejected" {
      val exception =
        shouldBeRejected {
          agentOptions(["--name", "test", "--proxy", "host", "--max_content_length_mbytes", "0"], false)
        }
      exception.message shouldContain "maxContentLengthMBytes"
    }

    "maxContentLengthMBytes of 0 from config should be rejected" {
      shouldBeRejected {
        agentOptions(["--name", "test", "--proxy", "host", "-Dagent.http.maxContentLengthMBytes=0"], false)
      }
    }

    // ==================== Failover Endpoint Resolution ====================
    //
    // The config's endpoints are used only when neither --proxy nor PROXY_HOSTNAME is given (see
    // AgentOptions.proxyHostnameSpec). The tests below that read a configured list pass no --proxy.

    "agent.proxy.endpoints should resolve to an ordered spec that re-parses intact" {
      val options = agentOptions(["--name", "test", "--config", ENDPOINTS_CONFIG_FILE], false)

      // Order preserved, agent.proxy.port (50052) applied to the entry that carries no port, and the
      // IPv6 literal still bracketed so it re-parses to the same host and port it was configured with.
      options.proxyHostname shouldBe "proxy-a:50052,proxy-b:50443,[2001:db8::1]:50444"

      parseEndpointList(options.proxyHostname, DEFAULT_GRPC_PORT) shouldBe
        [
          HostPort("proxy-a", 50052),
          HostPort("proxy-b", 50443),
          HostPort("2001:db8::1", 50444),
        ]
    }

    // --proxy overrides agent.proxy.endpoints wholesale rather than merging, matching the precedence
    // every other option in AgentOptions follows.
    "an explicit --proxy should override a configured endpoint list wholesale" {
      val options =
        agentOptions(["--name", "test", "--config", ENDPOINTS_CONFIG_FILE, "--proxy", "override:1234"], false)

      options.proxyHostname shouldBe "override:1234"
    }

    // agent.proxy.port is the default port for every entry, not just those read from config: a host-only --proxy
    // or PROXY_HOSTNAME used to fall through to 50051.
    "a host-only --proxy should take its port from agent.proxy.port" {
      val options =
        agentOptions(
          ["--name", "test", "--proxy", "proxy-a,proxy-b:1234,[2001:db8::1]", "-Dagent.proxy.port=60000"],
          false,
        )
      options.proxyHostname shouldBe "proxy-a:60000,proxy-b:1234,[2001:db8::1]:60000"
    }

    "a comma-separated --proxy should resolve to multiple endpoints" {
      val options = agentOptions(["--name", "test", "--proxy", "first:1234,second:5678"], false)

      parseEndpointList(options.proxyHostname, DEFAULT_GRPC_PORT) shouldBe
        [HostPort("first", 1234), HostPort("second", 5678)]
    }

    // November #10: the config's endpoints were parsed before PROXY_HOSTNAME was checked, so the env var couldn't
    // override a malformed or blank config value; the agent failed at startup on the value it was told to ignore. Env
    // vars can't be set in-process, so these call the resolution AgentOptions makes with the variable's value.
    "PROXY_HOSTNAME should override a malformed agent.proxy.endpoints entry without parsing it" {
      val proxy = testConfigVals("""agent.proxy.endpoints = ["proxy-a:5005x"]""").agent.proxy

      AgentOptions.proxyHostnameSpec(cliValue = "", envValue = "127.0.0.1:1", proxy = proxy) shouldBe "127.0.0.1:1"
    }

    "PROXY_HOSTNAME should override a blank agent.proxy.hostname" {
      val proxy = testConfigVals("""agent.proxy.hostname = "" """).agent.proxy

      AgentOptions.proxyHostnameSpec(cliValue = "", envValue = "proxy-b", proxy = proxy) shouldBe "proxy-b"
    }

    // As EmbeddedAgentConfig.namesProxy reads it: a blank PROXY_HOSTNAME, as Compose's ${PROXY_HOSTNAME} gives with
    // nothing exported, names no proxy. It replaced the configured endpoints with none, so an embedded agent that
    // namesProxy had approved failed to start on "No proxy endpoints found in ''" (December 16 review, #46). Its value
    // is read as AgentOptions reads it, with EnvVars.valueIn, from a lookup in place of System::getenv.
    "a blank PROXY_HOSTNAME should leave the configured endpoints in place" {
      val proxy = testConfigVals("""agent.proxy.endpoints = ["proxy-a:50052", "proxy-b"]""").agent.proxy

      assertSoftly {
        ["", "  "].forEach { blank ->
          val envValue = PROXY_HOSTNAME.valueIn(mapOf(PROXY_HOSTNAME.name to blank)::get)
          AgentOptions.proxyHostnameSpec(cliValue = "", envValue = envValue, proxy = proxy) shouldBe
            "proxy-a:50052,proxy-b"
        }
      }
    }

    "--proxy should override a malformed agent.proxy.endpoints entry, whatever PROXY_HOSTNAME holds" {
      val proxy = testConfigVals("""agent.proxy.endpoints = ["proxy-a:5005x"]""").agent.proxy

      AgentOptions.proxyHostnameSpec(cliValue = "cli-host:2", envValue = "env-host:3", proxy = proxy) shouldBe
        "cli-host:2"
    }

    // The config value is still checked when it's the one used.
    "a malformed or blank agent.proxy.endpoints entry should still fail with no override" {
      shouldBeRejected { agentOptionsFromConfig("""agent.proxy.endpoints = ["proxy-a:5005x"]""") }
        .message.orEmpty() shouldContain "5005x"
      shouldBeRejected { agentOptionsFromConfig("""agent.proxy.endpoints = ["proxy-a", " "]""") }
        .message.orEmpty() shouldContain "agent.proxy.endpoints has a blank entry"
      shouldBeRejected { agentOptionsFromConfig("""agent.proxy.hostname = "" """) }
        .message.orEmpty() shouldContain "No proxy endpoints found in ''"
    }

    "an address with more than a host and port should fail startup, from the CLI or the config" {
      val message = "Proxy endpoint 'https://proxy.example.com/' isn't a host and port: write only those, such as"
      val config = ["""proxy.hostname = "$SLASHED"""", """proxy.endpoints = ["good:1234", "$SLASHED"]"""]
      assertSoftly {
        config.forEach { setting ->
          shouldBeRejected { agentOptionsFromConfig("agent.$setting") }.message.orEmpty() shouldContain message
        }
        shouldBeRejected { agentOptions(["--name", "test", "--proxy", SLASHED], false) }
          .message.orEmpty() shouldContain message
      }
    }

    // A hostname with a comma is a list, as --proxy and PROXY_HOSTNAME have one
    "agent.proxy.hostname should take a list too" {
      agentOptionsFromConfig("""agent.proxy.hostname = "proxy-a,proxy-b:1234" """).proxyHostname shouldBe
        "proxy-a:50051,proxy-b:1234"
    }

    "a login in a proxy's address should be left out of the endpoints and the log" {
      val address = "HTTPS://bob:hunter2@proxy-a"
      [
        { agentOptionsFromConfig("""agent.proxy.hostname = "$address"""") },
        { agentOptionsFromConfig("", extraArgs = ["--proxy", address]) },
      ].forEach { options ->
        val events =
          captureLogs("io.prometheus") { options().proxyHostname shouldBe "proxy-a:50051" }.map { it.formattedMessage }

        events.single { it.startsWith("proxyHostname:") } shouldBe "proxyHostname: proxy-a:50051"
        events.single { "connects in plaintext" in it } shouldContain "proxy-a:50051"
        events.single { "login in a proxy's address isn't used" in it } shouldContain "agent.agentToken"
        events.forEach {
          it shouldNotContain "bob"
          it shouldNotContain "hunter2"
        }
      }
    }

    // Neither gRPC nor Java can check a certificate for a name a URL can't have
    "a proxy whose name no certificate is checked for should be warned of with TLS, unless another is set" {
      fun warnings(vararg args: String) =
        captureLogs<AgentOptions> { agentOptionsFromConfig("", extraArgs = args.toList()) }
          .filter { it.level == Level.WARN && "can't connect with TLS" in it.formattedMessage }
          .map { it.formattedMessage }

      warnings("--tls", "--proxy", "proxy-a,prom_proxy:1234,proxy.1a").single().apply {
        this shouldContain "called prom_proxy:1234, proxy.1a:50051:"
        this shouldContain "agent.tls.overrideAuthority to a name without an underscore"
      }
      warnings("--tls", "--proxy", "prom_proxy", "--override", "proxy.example.com").shouldBeEmpty()
      // Java refuses such a name from an override too, but takes one a URL can't have for another reason
      warnings("--tls", "--proxy", "proxy-a", "--override", "prom_proxy").single() shouldContain "called prom_proxy:"
      warnings("--tls", "--proxy", "proxy.1a", "--override", "proxy.1a").shouldBeEmpty()
      warnings("--tls", "--proxy", "proxy-a,127.0.0.1,[::1]").shouldBeEmpty()
      warnings("--proxy", "prom_proxy").shouldBeEmpty()
    }

    "a malformed endpoint should fail at option resolution rather than at connect time" {
      val e =
        shouldBeRejected {
          agentOptions(["--name", "test", "--proxy", "good:1234,bad:notaport"], false)
        }
      e.message.orEmpty() shouldContain "notaport"
    }

    // ==================== Agent token over cleartext ====================

    // The agent attaches its token to every gRPC call. The channel uses TLS with tls.enabled, when a certificate and
    // key are set, or when a trust store alone is set (server-authenticated TLS); otherwise the token crosses the
    // network in plaintext, where anyone who can observe the traffic can capture and replay it.

    "the channel should use TLS with a trust collection alone, or a certificate and key, and plaintext without TLS" {
      val trust = """agent.tls.trustCertCollectionFilePath = "${TestCerts.CA_CERT}""""
      val certificate =
        """agent.tls { certChainFilePath = "${TestCerts.CLIENT_CERT}", privateKeyFilePath = "${TestCerts.CLIENT_KEY}" }"""

      agentOptionsFromConfig(trust).usesTls.shouldBeTrue()
      agentOptionsFromConfig(certificate).usesTls.shouldBeTrue()
      agentOptionsFromConfig("").usesTls.shouldBeFalse()
    }

    // December 4 audit, #19: TLS to a proxy whose certificate the JVM trusts, with no trust collection to set.
    "tls.enabled should turn TLS on alone, from the config or the CLI" {
      agentOptionsFromConfig("agent.tls.enabled = true").apply {
        tlsEnabled.shouldBeTrue()
        usesTls.shouldBeTrue()
      }
      agentOptionsFromConfig("", extraArgs = ["--tls"]).usesTls.shouldBeTrue()
      agentOptionsFromConfig("").apply {
        tlsEnabled.shouldBeFalse()
        usesTls.shouldBeFalse()
      }
    }

    "a token should lose the line breaks at its end, from the CLI or the config, and be none with nothing else" {
      fun token(vararg args: String) = agentOptions(["--proxy", "host"] + args, exitOnMissingConfig = false).agentToken

      token("--agent_token", "tok-3n7\n") shouldBe "tok-3n7"
      token("-Dagent.agentToken=tok-3n7\r\n") shouldBe "tok-3n7"
      token("--agent_token", "\n") shouldBe ""
    }

    "a token no gRPC header can carry should fail startup, named and not shown" {
      val failure =
        shouldThrow<ConfigLoadException> {
          agentOptions(["--proxy", "host", "--agent_token", "tok\t3n7"], exitOnMissingConfig = false)
        }
      failure.message shouldContain
        "agent.agentToken (--agent_token, AGENT_TOKEN) has a character a gRPC header can't carry"
      generateSequence<Throwable>(failure) { it.cause }.forEach { it.toString() shouldNotContain "3n7" }
    }

    "a token without TLS should log the cleartext warning, and with tls.enabled, not" {
      fun cleartextWarnings(config: String) =
        captureLogs<AgentOptions> { agentOptionsFromConfig(config) }
          .filter { it.level == Level.WARN && "cleartext" in it.formattedMessage }

      cleartextWarnings("""agent.agentToken = "tok"""").single().formattedMessage shouldContain "tls.enabled"
      cleartextWarnings("""agent { agentToken = "tok", tls.enabled = true }""").shouldBeEmpty()
      cleartextWarnings("").shouldBeEmpty()
    }

    // The scheme is dropped from the endpoint, and turns nothing on, so such an agent said nothing of its traffic going
    // out as it is.
    "an https:// endpoint without TLS should log a warning that names it, and with tls.enabled, not" {
      fun plaintextWarnings(
        config: String,
        vararg args: String,
      ) = captureLogs<AgentOptions> { agentOptionsFromConfig(config, extraArgs = args.toList()) }
        .filter { it.level == Level.WARN && "plaintext" in it.formattedMessage }
        .map { it.formattedMessage }

      val endpoints = """agent.proxy.endpoints = ["http://proxy-a", "HTTPS://proxy-b:443", "proxy-c"]"""
      plaintextWarnings(endpoints).single().apply {
        this shouldContain "proxy-b:443"
        this shouldNotContain "proxy-a"
        this shouldContain "tls.enabled"
      }
      plaintextWarnings("""agent.proxy.hostname = "https://proxy-b"""").single() shouldContain "proxy-b:50051"
      plaintextWarnings("", "--proxy", "https://proxy-d:443,proxy-e").single() shouldContain "proxy-d:443"
      plaintextWarnings(endpoints, "--tls").shouldBeEmpty()
      plaintextWarnings(endpoints, "--proxy", "proxy-e").shouldBeEmpty()
    }

    // ==================== Invalid settings when embedded ====================

    // November #8: a -D override merges into the config after it's loaded, and ConfigVals reads its type after that,
    // both outside readConfig's failure handling, so either failure escaped as a Typesafe ConfigException.
    "a wrong-typed -D override should throw ConfigLoadException when embedded" {
      val e =
        shouldThrow<ConfigLoadException> {
          agentOptions(["--name", "test", "--proxy", "host", "-Dagent.scrapeTimeoutSecs=abc"], false)
        }
      e.message shouldContain "scrapeTimeoutSecs"
    }

    // A -D key is read as a path, which a leading dot doesn't make. Its value, taken as written, can't fail to parse.
    "a -D override that doesn't parse should throw ConfigLoadException when embedded" {
      val e =
        shouldThrow<ConfigLoadException> {
          agentOptions(["--name", "test", "--proxy", "host", "-D.agent.name=test"], false)
        }
      e.cause.shouldBeInstanceOf<ConfigException.BadPath>()
      e.message shouldContain ".agent.name"
    }

    // ==================== In-memory config ====================

    // Agent.startAsyncAgent(Config): a host passes the agent's settings in memory, so no config file holds them on
    // disk.
    "an in-memory config should supply the agent's settings" {
      val options =
        AgentOptions(
          ConfigFactory.parseString(
            """
            agent {
              name = in-memory
              proxy { hostname = proxy.example.com, port = 50443 }
              agentToken = "0123456789abcdef"
              tls.overrideAuthority = prometheus-proxy
            }
            """.trimIndent(),
          ),
        )
      options.agentName shouldBe "in-memory"
      options.proxyHostname shouldBe "proxy.example.com:50443"
      options.agentToken shouldBe "0123456789abcdef"
      options.overrideAuthority shouldBe "prometheus-proxy"
    }

    // As a config file does, it falls back to the built-in defaults, the agent's reference.conf
    // (BaseOptions.defaultConfig).
    "an in-memory config should fall back to the built-in defaults" {
      val options = AgentOptions(ConfigFactory.parseString("agent.name = in-memory"))
      options.scrapeTimeoutSecs shouldBe testConfigVals("").agent.scrapeTimeoutSecs
      options.proxyHostname shouldBe "localhost:$DEFAULT_GRPC_PORT"
    }

    // It is resolved as a config file is, so an optional substitution of an unset environment variable keeps the
    // value.
    "an in-memory config should resolve an optional substitution" {
      val config =
        ConfigFactory.parseString($$"agent.name = in-memory\nagent.name = ${?PROMETHEUS_PROXY_UNSET_TEST_VAR}")
      AgentOptions(config).agentName shouldBe "in-memory"
    }

    // Its loggers follow the application's logging configuration, not the standalone agent's logback.xml, which gives
    // info, so its startup log says so rather than info
    "an embedded agent with no logLevel should log that the application's logging sets it" {
      val logged =
        captureLogs("io.prometheus.common") { AgentOptions(ConfigFactory.parseString("agent.name = in-memory")) }

      ("agent.logLevel: unset, the application's logging configuration sets it" in logged.map { it.formattedMessage })
        .shouldBeTrue()
    }

    "an in-memory config with an unresolved substitution should throw ConfigLoadException" {
      val config = ConfigFactory.parseString($$"agent.name = ${missing.value}")
      val e = shouldThrow<ConfigLoadException> { AgentOptions(config) }
      e.message shouldContain "missing.value"
    }

    // The PEM a host holds goes in as it is, line breaks and all, with no file to write.
    "an in-memory config should take the trusted certificate as PEM text" {
      val pem = File("testing/certs/ca.pem").readText()
      val tls = mapOf("trustCertCollectionPem" to pem)
      val options = AgentOptions(ConfigValueFactory.fromMap(mapOf("agent" to mapOf("tls" to tls))).toConfig())
      options.hasTrustCertCollection.shouldBeTrue()
      options.trustCertCollectionFilePath shouldBe ""
    }

    // ==================== Parse-only Options ====================

    // Agent.startSyncAgent first builds parse-only options, just to handle -u and -v before the banner is logged. That
    // pass must not load the config: the options built next load it, and assignConfigVals() logs every setting, so
    // loading it here too would log them all twice, the first time ahead of the banner (and fetch a config URL twice).
    "parse-only options should not load the config" {
      val args = arrayOf("--name", "test", "--proxy", "host", "--config", "no-such-dir/missing-agent.conf")

      shouldThrow<ConfigLoadException> { AgentOptions(args, false) }
      shouldNotThrowAny { AgentOptions(args, false, parseOnly = true) }
    }

    // Embedded (exitOnMissingConfig false), a -v that would exit a standalone agent throws instead.
    "parse-only options should still handle -v" {
      val exception = shouldThrow<ConfigLoadException> { AgentOptions(arrayOf("-v"), false, parseOnly = true) }
      exception.message shouldContain "Version requested"
    }
  }

  companion object {
    // 4 MiB, gRPC's default inbound message limit, less 64 KiB for the rest of the message.
    private const val MAX_PAYLOAD_BYTES = 4 * 1024 * 1024 - 64 * 1024
    private const val MAX_CHUNK_KBS = MAX_PAYLOAD_BYTES / 1024

    private const val SLASHED = "https://proxy.example.com/"
    private const val ENDPOINTS_CONFIG_FILE = "config/test-configs/proxy-endpoints.conf"
    private const val DISCOVERY_FILE_ARG = "-Dagent.discovery.file.path=discovered.conf"
  }
}
