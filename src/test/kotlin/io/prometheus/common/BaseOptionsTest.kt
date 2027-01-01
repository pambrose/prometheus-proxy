@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldBeEmpty
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeEmpty
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.common.BaseOptions.Companion.resolveBoolean
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Dispatchers
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.io.path.createTempFile

@Suppress("LargeClass")
class BaseOptionsTest : StringSpec() {
  init {
    // ==================== Shared Option Defaults (via ProxyOptions) ====================

    "adminEnabled should default to false" {
      val options = proxyOptions([])
      options.adminEnabled.shouldBeFalse()
    }

    "metricsEnabled should default to false" {
      val options = proxyOptions([])
      options.metricsEnabled.shouldBeFalse()
    }

    "debugEnabled should default to false" {
      val options = proxyOptions([])
      options.debugEnabled.shouldBeFalse()
    }

    "transportFilterDisabled should default to false" {
      val options = proxyOptions([])
      options.transportFilterDisabled.shouldBeFalse()
    }

    "certChainFilePath should default to empty" {
      val options = proxyOptions([])
      options.certChainFilePath.shouldBeEmpty()
    }

    "privateKeyFilePath should default to empty" {
      val options = proxyOptions([])
      options.privateKeyFilePath.shouldBeEmpty()
    }

    "trustCertCollectionFilePath should default to empty" {
      val options = proxyOptions([])
      options.trustCertCollectionFilePath.shouldBeEmpty()
    }

    "logLevel should default to empty" {
      val options = proxyOptions([])
      options.logLevel.shouldBeEmpty()
    }

    // ==================== Admin Option Overrides ====================

    "adminEnabled should be settable via -r flag" {
      val options = proxyOptions(["-r"])
      options.adminEnabled shouldBe true
    }

    "adminPort should be settable via -i flag" {
      val options = proxyOptions(["-i", "9000"])
      options.adminPort shouldBe 9000
    }

    "metricsEnabled should be settable via -e flag" {
      val options = proxyOptions(["-e"])
      options.metricsEnabled shouldBe true
    }

    "metricsPort should be settable via -m flag" {
      val options = proxyOptions(["-m", "9100"])
      options.metricsPort shouldBe 9100
    }

    "debugEnabled should be settable via -b flag" {
      val options = proxyOptions(["-b"])
      options.debugEnabled shouldBe true
    }

    // ==================== Transport Filter and TLS ====================

    "isTlsEnabled should be false when no TLS options set" {
      val options = proxyOptions([])
      options.isTlsEnabled shouldBe false
    }

    // Bug #3: isTlsEnabled requires BOTH cert and key (AND, not OR)
    "isTlsEnabled should be true when both cert and key are set" {
      val options = proxyOptions(["-t", "/path/to/cert.pem", "-k", "/path/to/key.pem"])
      options.isTlsEnabled shouldBe true
    }

    "partial TLS config with only cert should fail fast" {
      val ex =
        shouldThrow<IllegalArgumentException> {
          proxyOptions(["-t", "/path/to/cert.pem"])
        }
      ex.message shouldContain "private key file is missing"
    }

    "partial TLS config with only key should fail fast" {
      val ex =
        shouldThrow<IllegalArgumentException> {
          proxyOptions(["-k", "/path/to/key.pem"])
        }
      ex.message shouldContain "certificate chain file is missing"
    }

    "transportFilterDisabled should be settable via --tf_disabled" {
      val options = proxyOptions(["--tf_disabled"])
      options.transportFilterDisabled shouldBe true
    }

    "transportFilterDisabled should accept hyphenated variant --tf-disabled" {
      val options = proxyOptions(["--tf-disabled"])
      options.transportFilterDisabled shouldBe true
    }

    "certChainFilePath should be settable via -t flag" {
      val options = proxyOptions(["-t", "/path/to/cert.pem", "-k", "/path/to/key.pem"])
      options.certChainFilePath shouldBe "/path/to/cert.pem"
    }

    "privateKeyFilePath should be settable via -k flag" {
      val options = proxyOptions(["-t", "/path/to/cert.pem", "-k", "/path/to/key.pem"])
      options.privateKeyFilePath shouldBe "/path/to/key.pem"
    }

    "trustCertCollectionFilePath should be settable via -s flag" {
      val options = proxyOptions(["-s", "/path/to/trust.pem"])
      options.trustCertCollectionFilePath shouldBe "/path/to/trust.pem"
    }

    // ==================== KeepAlive Settings ====================

    "keepAliveTimeSecs should be settable via --keepalive_time_secs" {
      val options = proxyOptions(["--keepalive_time_secs", "600"])
      options.keepAliveTimeSecs shouldBe 600L
    }

    "keepAliveTimeoutSecs should be settable via --keepalive_timeout_secs" {
      val options = proxyOptions(["--keepalive_timeout_secs", "30"])
      options.keepAliveTimeoutSecs shouldBe 30L
    }

    // ==================== Dynamic Parameters ====================

    "dynamic params should be empty by default" {
      val options = proxyOptions([])
      options.dynamicParams.size shouldBe 0
    }

    "dynamic params should capture -D values" {
      val options = proxyOptions(["-Dproxy.http.port=9999"])
      options.dynamicParams.size shouldBe 1
    }

    // ==================== Shared Defaults via AgentOptions ====================

    "agent adminEnabled should default to false" {
      val options = agentOptions(["--name", "test", "--proxy", "host"], false)
      options.adminEnabled.shouldBeFalse()
    }

    "agent metricsEnabled should default to false" {
      val options = agentOptions(["--name", "test", "--proxy", "host"], false)
      options.metricsEnabled.shouldBeFalse()
    }

    "agent debugEnabled should default to false" {
      val options = agentOptions(["--name", "test", "--proxy", "host"], false)
      options.debugEnabled.shouldBeFalse()
    }

    // An embedded agent's logLevel sets Logback's io.prometheus logger, which is JVM-wide, so the levels are put back
    // afterwards: left at DEBUG, the logger changed what every later spec in the JVM captured from its loggers.
    "agent logLevel should be settable via --log_level" {
      withLogLevelsRestored { _, project ->
        val options = agentOptions(
          ["--name", "test", "--proxy", "host", "--log_level", "DEBUG"],
          false,
        )
        options.logLevel shouldBe "DEBUG"
        project.level shouldBe Level.DEBUG
      }
    }

    // A standalone process's DEBUG set the root logger, so grpc-netty logged each call's headers, every agent's token
    // among them, and Ktor's client at TRACE a target's URL with its credentials (December 4 audit, #15). A noisier
    // level now sets the project's loggers alone.
    "a standalone process's DEBUG should set the io.prometheus loggers and leave the root logger at INFO" {
      withLogLevelsRestored { root, project ->
        root.level = Level.INFO
        project.level = null

        proxyOptions(["--log_level", "debug"])

        project.level shouldBe Level.DEBUG
        root.level shouldBe Level.INFO
        (LoggerFactory.getLogger("io.grpc.netty") as Logger).effectiveLevel shouldBe Level.INFO
      }
    }

    // A quieter level still quiets a standalone process's libraries, as it always did.
    "a standalone process's WARN should set the root logger as well as the io.prometheus loggers" {
      withLogLevelsRestored { root, project ->
        root.level = Level.INFO
        project.level = null

        proxyOptions(["--log_level", "WARN"])

        project.level shouldBe Level.WARN
        root.level shouldBe Level.WARN
      }
    }

    // ==================== Config File Loading Tests ====================

    "should load config from conf file" {
      val options =
        proxyOptionsFromConfig(
          """
          proxy {
            http.port = 9999
          }
          """,
        )
      options.proxyPort shouldBe 9999
    }

    "should load config from json file" {
      val options =
        proxyOptionsFromConfig(
          """
          {
            "proxy": {
              "http": {
                "port": 7777
              }
            }
          }
          """,
          suffix = ".json",
        )
      options.proxyPort shouldBe 7777
    }

    "should load config from properties file" {
      val options = proxyOptionsFromConfig("proxy.http.port=6666", suffix = ".properties")
      options.proxyPort shouldBe 6666
    }

    // ==================== Config File Loading over HTTP (URL branch) ====================
    // The file-based tests above skip the URL branch of readConfig(). These serve a config over HTTP to exercise it and
    // the JSON/CONF syntax detection.

    "should load conf config from http url" {
      verifyHttpConfigLoads("config.conf", "proxy { http.port = 4444 }", expectedPort = 4444)
    }

    "should load json config from http url" {
      verifyHttpConfigLoads("config.json", """{ "proxy": { "http": { "port": 3333 } } }""", expectedPort = 3333)
    }

    "dynamic params should strip surrounding quotes" {
      val options = proxyOptions(["-Dproxy.http.port=\"5555\""])
      options.proxyPort shouldBe 5555
    }

    // ==================== Bug #15: Config resolution with single resolve() ====================

    "config with variable substitution should resolve correctly" {
      val options =
        proxyOptionsFromConfig(
          $$"""
          proxy {
            http.port = 8888
            admin.port = ${proxy.http.port}
          }
          """,
        )
      options.proxyPort shouldBe 8888
      // Variable substitution resolved: admin.port = proxy.http.port = 8888
      options.configVals.proxy.admin.port shouldBe 8888
    }

    // ==================== Bug #19: Version flag handled after parsing ====================

    // -v once called exitProcess(0) from inside JCommander's validator, mid-parse. It's now acted on after the whole
    // command line parses, through exitOrThrow, which throws in an embedded agent rather than ending this JVM: an
    // option after -v that doesn't parse is still refused, and with none, -v throws once the parse is done. The forked
    // specs below check the standalone exit, with code 0.
    "the version flag should be acted on after parsing, and throw rather than exit when embedded" {
      val refused =
        shouldThrow<ConfigLoadException> {
          agentOptions(["--proxy", "host", "-v", "--admin_port", "not_a_number"], exitOnMissingConfig = false)
        }
      val version =
        shouldThrow<ConfigLoadException> {
          agentOptions(["--proxy", "host", "-v", "-b"], exitOnMissingConfig = false)
        }

      refused.message.shouldNotBeNull() shouldContain "admin_port"
      version.message shouldBe "Version requested via -v/--version"
    }

    // ==================== Finding 5: parseArgs must not exitProcess in embedded mode ====================

    // In embedded mode (exitOnMissingConfig = false) a JCommander ParameterException must throw a
    // catchable ConfigLoadException rather than exitProcess(1), which would kill the host JVM.
    // (The exitProcess CLI path cannot be asserted directly here: exitProcess would terminate the
    // test worker -- same reason the version flag test above exercises only the embedded, throwing path.)
    "Finding 5: invalid CLI option throws ConfigLoadException when exitOnMissingConfig is false" {
      val ex =
        shouldThrow<ConfigLoadException> {
          agentOptions(["--proxy", "host", "--admin_port", "not_a_number"], exitOnMissingConfig = false)
        }
      ex.message.shouldNotBeEmpty()
    }

    "Finding 5: unknown CLI flag throws ConfigLoadException when exitOnMissingConfig is false" {
      shouldThrow<ConfigLoadException> {
        agentOptions(["--proxy", "host", "--this-flag-does-not-exist"], exitOnMissingConfig = false)
      }
    }

    // The -u/--usage and -v/--version arms of exitOrThrow are separately reachable from the
    // ParameterException arm above, and are the two that fire on a *successful* invocation. In embedded
    // mode they must throw rather than exit, so a stray -v in a host's args cannot kill the host JVM.
    "Finding 5: version flag throws ConfigLoadException when exitOnMissingConfig is false" {
      val ex =
        shouldThrow<ConfigLoadException> {
          agentOptions(["--proxy", "host", "-v"], exitOnMissingConfig = false)
        }
      ex.message shouldContain "Version"
    }

    "Finding 5: usage flag throws ConfigLoadException when exitOnMissingConfig is false" {
      val ex =
        shouldThrow<ConfigLoadException> {
          agentOptions(["--proxy", "host", "-u"], exitOnMissingConfig = false)
        }
      ex.message shouldContain "Usage"
    }

    // ==================== Standalone CLI must exit 0 for --version / --usage ====================

    // exitOnMissingConfig answers "is a config file required?", not "am I embedded?". ProxyOptions never
    // passes it -- the proxy runs fine with no config file -- so gating the -u/-v exit on it made the
    // standalone proxy take the embedded throw-branch: `prometheus-proxy.jar --version` printed the
    // version and then died with an uncaught ConfigLoadException and exit code 1 instead of exiting 0.
    //
    // exitProcess cannot be asserted in-process (it would terminate the test worker), which is precisely
    // why that regression shipped unnoticed. These specs fork a JVM and assert the real exit code, so the
    // CLI contract documented on the version/usage @Parameter fields is actually pinned.

    "standalone Proxy CLI prints the version and exits 0" {
      val result = runCliMain("io.prometheus.Proxy", "--version")
      result.exitCode shouldBe 0
      result.output shouldContain "Version"
    }

    "standalone Proxy CLI prints usage and exits 0" {
      runCliMain("io.prometheus.Proxy", "--usage").exitCode shouldBe 0
    }

    // The usage gives each option's default, and -D's is the map its values go in
    "the usage should leave out what -D sets" {
      val result = runCliMain("io.prometheus.Proxy", "--usage", "-Dproxy.agentToken=s3cr3t")
      result.exitCode shouldBe 0
      result.output shouldContain "--agent_token"
      result.output shouldNotContain "s3cr3t"
    }

    "standalone Proxy CLI exits 1 on an option given its value with an equals sign, without the value" {
      val result = runCliMain("io.prometheus.Proxy", "--agent_token=s3cr3t")
      result.exitCode shouldBe 1
      result.output shouldContain "Unknown option: --agent_token=***"
      result.output shouldNotContain "s3cr3t"
    }

    "standalone Agent CLI prints the version and exits 0" {
      val result = runCliMain("io.prometheus.Agent", "--version")
      result.exitCode shouldBe 0
      result.output shouldContain "Version"
    }

    // kotlin-logging prints this line to stdout when the first logger is created, which for Proxy and Agent
    // happens in their GenericService superclass's static initializer, before main() runs. The fat JARs'
    // Main-Class launchers turn it off first, and only a fresh JVM shows whether they do it in time.
    "Proxy fat JAR launcher prints the version without the kotlin-logging startup message" {
      val result = runCliMain("io.prometheus.proxy.ProxyLauncher", "--version")
      result.exitCode shouldBe 0
      result.output shouldContain "Version"
      result.output shouldNotContain KOTLIN_LOGGING_STARTUP_LINE
    }

    "Agent fat JAR launcher prints the version without the kotlin-logging startup message" {
      val result = runCliMain("io.prometheus.agent.AgentLauncher", "--version")
      result.exitCode shouldBe 0
      result.output shouldContain "Version"
      result.output shouldNotContain KOTLIN_LOGGING_STARTUP_LINE
    }

    // Same conflation as above, in readConfig's parse-failure path: a standalone CLI given a config file
    // it cannot parse should log the reason and exit non-zero, not terminate on an uncaught
    // ConfigLoadException. The blank-config branch is a separate question and correctly stays gated on
    // exitOnMissingConfig -- the Proxy falls back to the built-in reference config when given none.
    "standalone Proxy CLI fails cleanly on a malformed config file" {
      val badConfig = File(createTempDirectory().toFile(), "bad.conf")
      badConfig.writeText("this is { not valid hocon [[[")

      val result = runCliMain("io.prometheus.Proxy", "-c", badConfig.absolutePath)

      result.exitCode shouldBe 1
      result.output shouldNotContain "Exception in thread"
    }

    // November 26 #42: a parse error quotes the text it stopped at, which can hold a URL with credentials, so the error
    // a config file's parse logs is redacted, its message and its exception, as a config URL's is. The message still
    // names the file and the line.
    "a config file's parse error should be logged without a URL's credentials" {
      val events =
        captureLogs<BaseOptions> {
          shouldThrow<ConfigLoadException> {
            agentOptionsFromConfig("agent {\n  url \"http://user:$SECRET@host/metrics\"\n}")
          }
        }

      val error = events.single { "Key 'url" in it.formattedMessage }
      error.formattedMessage shouldContain ".conf: 3: Key 'url \"http://***@host/metrics\"' may not be followed"
      error.formattedMessage shouldNotContain SECRET
      error.throwableProxy.shouldNotBeNull().message shouldNotContain SECRET
    }

    "standalone Proxy CLI fails cleanly on a config file that does not exist" {
      val result = runCliMain("io.prometheus.Proxy", "-c", "/no/such/config.conf")

      result.exitCode shouldBe 1
      result.output shouldContain
        "Invalid config filename: /no/such/config.conf: " +
        "FileNotFoundException: /no/such/config.conf (No such file or directory)"
      result.output shouldNotContain "Exception in thread"
    }

    // The line named the config alone, so a file the process may not read, a directory, as Docker makes in place of a
    // bind mount's missing file, and a missing include all looked like a mistyped name
    "a config file that can't be read is named with the reason, or with the file it requires" {
      val directory = createTempDirectory("unread-config").toFile()
      try {
        val config = File(directory, "agent.conf").apply { writeText("agent.name = a") }
        val closed = File(directory, "closed.conf").apply { writeText("agent.name = a") }
        val requiring = File(directory, "requiring.conf").apply { writeText("""include required("closed.conf")""") }

        fun reasonFor(file: File): String {
          val events =
            captureLogs<BaseOptions> {
              shouldThrow<ConfigLoadException> { agentOptions(["--config", file.path], exitOnMissingConfig = false) }
            }
          return events.single { it.level == Level.ERROR }.formattedMessage
            .substringAfter("Invalid config filename: ${file.path}: FileNotFoundException: ")
        }

        val made = File(directory, "made.conf").apply { mkdir() }
        reasonFor(made) shouldBe "$made (Is a directory)"
        reasonFor(File(directory, "gone.conf")) shouldBe "$directory/gone.conf (No such file or directory)"
        closed.withoutAccess {
          reasonFor(closed) shouldBe "$closed (Permission denied)"
          reasonFor(requiring) shouldBe "$closed (Permission denied)"
        }
        agentOptions(["--config", config.path], exitOnMissingConfig = false).configVals.agent.name shouldBe "a"
      } finally {
        directory.deleteRecursively()
      }
    }

    // Typesafe finds a file's plain includes in the directory its File names, which a bare name has none of, so they
    // were skipped without a word. The included files' own keys, which the settings schema lacks, are logged as the
    // config loads, and the bad port or timeout then ends the process, whether or not they were read.
    "a config given by its bare name has its includes read, and theirs" {
      val directory = createTempDirectory("bare-config").toFile()
      try {
        ["agent" to "scrapeTimeoutSecs", "proxy" to "http.port"].forEach { (role, number) ->
          File(directory, "$role.conf").writeText(
            """
            include "$role-plain.conf"
            include file("$role-mid.conf")
            $role.$number = none
            """.trimIndent(),
          )
          File(directory, "$role-plain.conf").writeText("$role.fromPlainInclude = 1")
          File(directory, "$role-mid.conf").writeText("include \"$role-last.conf\"")
          File(directory, "$role-last.conf").writeText("$role.fromNestedInclude = 1")
        }

        val runs =
          [
            { runCliMain("io.prometheus.Proxy", "--config", "proxy.conf", directory = directory) },
            { runCliMain("io.prometheus.Proxy", "--config", "proxy", directory = directory) },
            {
              val environment = mapOf("PROXY_CONFIG" to "proxy.conf")
              runCliMain("io.prometheus.Proxy", directory = directory, environment = environment)
            },
            { runCliMain("io.prometheus.Agent", "--config", "agent.conf", directory = directory) },
          ].map { run -> async(Dispatchers.IO) { run() } }.awaitAll()

        assertSoftly {
          runs.forEach { result ->
            result.exitCode shouldBe 1
            result.output shouldContain "fromPlainInclude"
            result.output shouldContain "fromNestedInclude"
          }
        }
      } finally {
        directory.deleteRecursively()
      }
    }

    // November #8: a config that loads but holds a setting the process can't use escaped main() as an uncaught
    // exception, whose stack trace printed the Typesafe message, config URL and credentials first. Each now ends
    // startup as a config that can't be loaded does: one redacted log line, and exit code 1.
    "standalone Agent CLI exits 1 on a wrong-typed config value, without the config URL's credentials" {
      val result = runCliMainWithConfigUrl("io.prometheus.Agent", "agent { scrapeTimeoutSecs = \"abc\" }")

      result.exitCode shouldBe 1
      result.output shouldContain "scrapeTimeoutSecs"
      result.output shouldNotContain SECRET
      result.output shouldNotContain "Exception in thread"
    }

    "standalone Proxy CLI exits 1 on an unresolved substitution, without the config URL's credentials" {
      val result = runCliMainWithConfigUrl("io.prometheus.Proxy", $$"proxy { agentToken = ${missing.value} }")

      result.exitCode shouldBe 1
      result.output shouldContain "missing.value"
      result.output shouldNotContain SECRET
      result.output shouldNotContain "Exception in thread"
    }

    // The trust store is loaded as the Agent is built, after its options are resolved, so this covers the entry point's
    // handling of the Agent constructor's own checks.
    "standalone Agent CLI exits 1 on a trust store it can't load" {
      val result =
        runCliMainWithConfigUrl("io.prometheus.Agent", "agent { http.trustStorePath = \"/no/such/dir/store.jks\" }")

      result.exitCode shouldBe 1
      result.output shouldContain "trustStorePath"
      result.output shouldNotContain SECRET
      result.output shouldNotContain "Exception in thread"
    }

    "standalone Proxy CLI prints the version with no config file" {
      // --version with no -c exits 0. It exits as the arguments are parsed, before any config is read, so this
      // doesn't reach the blank-config fallback the Proxy runs on without a config file.
      runCliMain("io.prometheus.Proxy", "--version").exitCode shouldBe 0
    }

    // ==================== Missing Config ====================

    // A standalone agent needs a config: given neither --config nor AGENT_CONFIG, which runCliMain leaves out of the
    // fork's environment, it names both, the variable after a literal "$" (readConfig's multi-dollar template), and
    // exits 1.
    "standalone Agent CLI exits 1 naming --config and AGENT_CONFIG when given no config" {
      val result = runCliMain("io.prometheus.Agent")

      result.exitCode shouldBe 1
      result.output shouldContain $$"A configuration file or url must be specified with --config or $AGENT_CONFIG"
      result.output shouldNotContain "Exception in thread"
    }

    // ==================== ConfigVals Tests ====================

    "configVals should be initialized after construction" {
      val options = proxyOptions([])
      options.configVals.proxy.http.port shouldBeGreaterThan 0
      options.configVals.proxy.admin.pingPath.shouldNotBeEmpty()
    }

    // ==================== Bug #2: resolveBoolean priority tests (CLI > env > config) ====================

    "resolveBoolean should return config default when env is null and cli is false" {
      resolveBoolean(
        cliValue = false,
        cliExplicitlySet = false,
        envVarName = "TEST",
        envVarValue = null,
        configDefault = false,
      ).shouldBeFalse()
      resolveBoolean(
        cliValue = false,
        cliExplicitlySet = false,
        envVarName = "TEST",
        envVarValue = null,
        configDefault = true,
      ).shouldBeTrue()
    }

    "resolveBoolean should return cli=true regardless of env or config" {
      resolveBoolean(
        cliValue = true,
        cliExplicitlySet = true,
        envVarName = "TEST",
        envVarValue = null,
        configDefault = false,
      ).shouldBeTrue()
      resolveBoolean(
        cliValue = true,
        cliExplicitlySet = true,
        envVarName = "TEST",
        envVarValue = "false",
        configDefault = false,
      ).shouldBeTrue()
      resolveBoolean(
        cliValue = true,
        cliExplicitlySet = true,
        envVarName = "TEST",
        envVarValue = "true",
        configDefault = false,
      ).shouldBeTrue()
    }

    "resolveBoolean should let env=true override config=false when cli is false" {
      resolveBoolean(
        cliValue = false,
        cliExplicitlySet = false,
        envVarName = "TEST",
        envVarValue = "true",
        configDefault = false,
      ).shouldBeTrue()
    }

    "resolveBoolean should let env=false override config=true when cli is false" {
      resolveBoolean(
        cliValue = false,
        cliExplicitlySet = false,
        envVarName = "TEST",
        envVarValue = "false",
        configDefault = true,
      ).shouldBeFalse()
    }

    "resolveBoolean should handle case-insensitive TRUE" {
      resolveBoolean(
        cliValue = false,
        cliExplicitlySet = false,
        envVarName = "TEST",
        envVarValue = "TRUE",
        configDefault = false,
      ).shouldBeTrue()
    }

    "resolveBoolean should handle case-insensitive FALSE" {
      resolveBoolean(
        cliValue = false,
        cliExplicitlySet = false,
        envVarName = "TEST",
        envVarValue = "FALSE",
        configDefault = true,
      ).shouldBeFalse()
    }

    "resolveBoolean should handle mixed case True and False" {
      resolveBoolean(
        cliValue = false,
        cliExplicitlySet = false,
        envVarName = "TEST",
        envVarValue = "True",
        configDefault = false,
      ).shouldBeTrue()
      resolveBoolean(
        cliValue = false,
        cliExplicitlySet = false,
        envVarName = "TEST",
        envVarValue = "False",
        configDefault = true,
      ).shouldBeFalse()
    }

    "resolveBoolean should throw on invalid env var value" {
      val ex =
        shouldThrow<IllegalArgumentException> {
          resolveBoolean(
            cliValue = false,
            cliExplicitlySet = false,
            envVarName = "MY_VAR",
            envVarValue = "invalid",
            configDefault = false,
          )
        }
      ex.message shouldContain "MY_VAR"
      ex.message shouldContain "invalid"
    }

    "resolveBoolean should throw on empty string env var value" {
      shouldThrow<IllegalArgumentException> {
        resolveBoolean(
          cliValue = false,
          cliExplicitlySet = false,
          envVarName = "TEST",
          envVarValue = "",
          configDefault = false,
        )
      }
    }

    "resolveBoolean should throw on numeric env var value" {
      shouldThrow<IllegalArgumentException> {
        resolveBoolean(
          cliValue = false,
          cliExplicitlySet = false,
          envVarName = "TEST",
          envVarValue = "1",
          configDefault = false,
        )
      }
    }

    // ==================== Bug #2: resolveBoolean precedence (CLI > env > config) ====================

    "env=false should override config=true when no CLI flag" {
      resolveBoolean(
        cliValue = false,
        cliExplicitlySet = false,
        envVarName = "ADMIN_ENABLED",
        envVarValue = "false",
        configDefault = true,
      ).shouldBeFalse()
    }

    "an explicitly set CLI value should win over env=false" {
      resolveBoolean(
        cliValue = true,
        cliExplicitlySet = true,
        envVarName = "ADMIN_ENABLED",
        envVarValue = "false",
        configDefault = false,
      ).shouldBeTrue()
    }

    "config default should win when no CLI flag and no env var" {
      resolveBoolean(
        cliValue = false,
        cliExplicitlySet = false,
        envVarName = "ADMIN_ENABLED",
        envVarValue = null,
        configDefault = true,
      ).shouldBeTrue()
    }

    // ==================== Bug #7: resolveBoolean with cliExplicitlySet ====================

    "resolveBoolean with cliExplicitlySet=true and cliValue=false should return false" {
      resolveBoolean(
        cliValue = false,
        cliExplicitlySet = true,
        envVarName = "TEST",
        envVarValue = "true",
        configDefault = true,
      ).shouldBeFalse()
    }

    "resolveBoolean with cliExplicitlySet=true and cliValue=true should return true" {
      resolveBoolean(
        cliValue = true,
        cliExplicitlySet = true,
        envVarName = "TEST",
        envVarValue = "false",
        configDefault = false,
      ).shouldBeTrue()
    }

    "resolveBoolean with cliExplicitlySet=false should use env var" {
      resolveBoolean(
        cliValue = false,
        cliExplicitlySet = false,
        envVarName = "TEST",
        envVarValue = "true",
        configDefault = false,
      ).shouldBeTrue()
    }

    "resolveBoolean with cliExplicitlySet=false and no env should use config default" {
      resolveBoolean(
        cliValue = false,
        cliExplicitlySet = false,
        envVarName = "TEST",
        envVarValue = null,
        configDefault = true,
      ).shouldBeTrue()
    }

    "resolveBoolean explicit CLI=false should override env=true and config=true" {
      resolveBoolean(
        cliValue = false,
        cliExplicitlySet = true,
        envVarName = "TEST",
        envVarValue = "true",
        configDefault = true,
      ).shouldBeFalse()
    }

    // ==================== Int, Long, and String option precedence (CLI > env > config) ====================

    // A process can't set its own environment, so each resolution is given one, as EnvVars.valueIn is: a flag given
    // wins, -1 or an empty string marking one not given, then the variable, then the config.
    "the Int, Long, and String options should take the flag, then the environment, then the config" {
      val env = mapOf("PROXY_PORT" to "9191", "HANDSHAKE_TIMEOUT_SECS" to "61", "SD_PATH" to "env-sd")::get
      val noEnv = { _: String -> null }

      with(proxyOptions([])) {
        resolveIntOption(8181, EnvVars.PROXY_PORT, 8282, env) shouldBe 8181
        resolveIntOption(0, EnvVars.PROXY_PORT, 8282, env) shouldBe 0
        resolveIntOption(-1, EnvVars.PROXY_PORT, 8282, env) shouldBe 9191
        resolveIntOption(-1, EnvVars.PROXY_PORT, 8282, noEnv) shouldBe 8282

        resolveLongOption(30L, EnvVars.HANDSHAKE_TIMEOUT_SECS, 60L, env) shouldBe 30L
        resolveLongOption(-1L, EnvVars.HANDSHAKE_TIMEOUT_SECS, 60L, env) shouldBe 61L
        resolveLongOption(-1L, EnvVars.HANDSHAKE_TIMEOUT_SECS, 60L, noEnv) shouldBe 60L

        resolveStringOption("flag-sd", EnvVars.SD_PATH, "config-sd", env) shouldBe "flag-sd"
        resolveStringOption("", EnvVars.SD_PATH, "config-sd", env) shouldBe "env-sd"
        resolveStringOption("", EnvVars.SD_PATH, "config-sd", noEnv) shouldBe "config-sd"
      }
    }

    // A flag given wins without the variable being parsed, so a variable that doesn't parse fails startup only when no
    // flag overrides it.
    "an option should parse the environment only without a flag, and refuse a value it can't take" {
      val env = mapOf("HANDSHAKE_TIMEOUT_SECS" to "not-a-number")::get
      val options = proxyOptions([])

      options.resolveLongOption(30L, EnvVars.HANDSHAKE_TIMEOUT_SECS, 60L, env) shouldBe 30L
      val error =
        shouldThrow<IllegalArgumentException> {
          options.resolveLongOption(-1L, EnvVars.HANDSHAKE_TIMEOUT_SECS, 60L, env)
        }
      error.message shouldContain "HANDSHAKE_TIMEOUT_SECS"
      error.message shouldContain "not-a-number"
    }
  }

  private class CliResult(
    val exitCode: Int,
    val output: String,
  )

  // Runs a main class in a forked JVM on the test runtime classpath and captures its exit code. The only
  // way to assert an exitProcess() path: calling it in-process would terminate the test worker. The output
  // goes to a file rather than a pipe, so a process that never exits, such as one left running by a
  // non-daemon thread after main() throws, fails the test at the timeout instead of blocking the read. The fork's
  // environment leaves out every variable EnvVars reads, so a developer's own settings can't change what it does, and
  // takes [environment]'s. It runs in [directory], or in this process's.
  private fun runCliMain(
    mainClass: String,
    vararg args: String,
    directory: File? = null,
    environment: Map<String, String> = emptyMap(),
  ): CliResult {
    val javaBin =
      ProcessHandle.current().info().command()
        .orElse(File(File(System.getProperty("java.home"), "bin"), "java").path)
    val outputFile = createTempFile("cli-main", ".log").toFile()
    try {
      val process =
        ProcessBuilder([javaBin, "-cp", System.getProperty("java.class.path"), mainClass] + args)
          .redirectErrorStream(true)
          .redirectOutput(outputFile)
          .directory(directory)
          .apply {
            environment().keys.removeAll(EnvVars.entries.map { it.name }.toSet())
            environment().putAll(environment)
          }
          .start()
      val exited = process.waitFor(CLI_TIMEOUT_SECS, TimeUnit.SECONDS)
      if (!exited)
        process.destroyForcibly().waitFor()
      exited.shouldBeTrue()
      return CliResult(process.exitValue(), outputFile.readText())
    } finally {
      outputFile.delete()
    }
  }

  // Serves [config] at /agent.conf on a URL that carries credentials, and runs [mainClass] in a forked JVM with
  // `--config` set to that URL.
  private suspend fun runCliMainWithConfigUrl(
    mainClass: String,
    config: String,
  ): CliResult =
    servingFile("agent.conf", config) { port ->
      runCliMain(mainClass, "--config", "http://user:$SECRET@$LOOPBACK_HOST:$port/agent.conf")
    }

  // Serves the given config body over HTTP at /<fileName> and asserts the loaded proxy port.
  // Exercises the URL branch of readConfig() and the suffix-based syntax detection.
  private suspend fun verifyHttpConfigLoads(
    fileName: String,
    body: String,
    expectedPort: Int,
  ) {
    servingFile(fileName, body) { port ->
      proxyOptions(["-c", "http://localhost:$port/$fileName"]).proxyPort shouldBe expectedPort
    }
  }

  companion object {
    // Generous: the fork pays JVM startup on a cold CI machine, but --version exits before any config
    // load or port binding, so a healthy run finishes in well under a second.
    private const val CLI_TIMEOUT_SECS = 60L

    private const val KOTLIN_LOGGING_STARTUP_LINE = "kotlin-logging: initializing"

    private const val SECRET = "secret"
  }
}
