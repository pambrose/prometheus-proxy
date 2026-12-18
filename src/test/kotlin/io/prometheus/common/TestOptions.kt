package io.prometheus.common

import com.typesafe.config.ConfigFactory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.TestConfiguration
import io.kotest.core.test.Enabled
import io.kotest.core.test.EnabledOrReasonIf
import io.kotest.engine.test.TestResult
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.io.path.createTempFile
import io.prometheus.agent.AgentOptions
import io.prometheus.agent.EmbeddedAgentInfo
import io.prometheus.proxy.ProxyOptions

// Test-only factories that build ProxyOptions/AgentOptions from a List<String>.
// They pin the List<String> constructor overload so call sites can pass a collection
// literal (e.g. proxyOptions(["-p", "8080"])) without hitting the Array-vs-List overload
// ambiguity that a bare literal would create against the raw constructors.
fun proxyOptions(args: List<String>): ProxyOptions = ProxyOptions(args)

fun agentOptions(
  args: List<String>,
  exitOnMissingConfig: Boolean,
): AgentOptions = AgentOptions(args, exitOnMissingConfig)

/**
 * Builds [ConfigVals] from a HOCON fragment the way `BaseOptions.readConfig` does in production.
 *
 * The reference-config merge is mandatory, not cosmetic: tscfg emits an unguarded `c.getList()` for
 * every list-typed key, so a fixture built from a bare `parseString` throws `ConfigException.Missing`
 * the moment a new list is added to the schema — and [ConfigVals] eagerly constructs *both* the agent
 * and proxy trees, so an agent-side list breaks proxy-only fixtures too. Adding `agent.proxy.endpoints`
 * broke three such fixtures at once.
 */
fun testConfigVals(hocon: String): ConfigVals =
  ConfigVals(ConfigFactory.parseString(hocon.trimIndent()).withFallback(ConfigFactory.load()).resolve())

/**
 * Writes [contents] to a temp file and builds [ProxyOptions] from it via `--config`.
 *
 * [suffix] is load-bearing, not cosmetic: the local-file branch of `BaseOptions.readConfig` selects the parser from
 * the extension (`BaseOptions.getConfigSyntax`, as for the URL branch), so `.json` and `.properties` are parsed
 * differently from `.conf` or any other extension.
 *
 * An empty string can't be set with a CLI flag, where a blank value falls back to the config default. A config
 * file can set one, and so can an empty `-D` value (`-Dkey=`); either reaches the `require(... .isNotEmpty())`
 * guards in ProxyOptions.
 */
fun proxyOptionsFromConfig(
  contents: String,
  suffix: String = ".conf",
  extraArgs: List<String> = [],
): ProxyOptions = withConfigFile(contents, suffix) { proxyOptions(["--config", it] + extraArgs) }

/** Writes [contents] to a temp file and builds [AgentOptions] from it via `--config`, as for the proxy. */
fun agentOptionsFromConfig(
  contents: String,
  extraArgs: List<String> = [],
  suffix: String = ".conf",
): AgentOptions =
  withConfigFile(contents, suffix) { agentOptions(["--config", it] + extraArgs, exitOnMissingConfig = false) }

/**
 * An embedded agent's rejection of a setting (exitOnMissingConfig false): the [ConfigLoadException] it throws, rather
 * than exiting, with the [IllegalArgumentException] that rejected it as the cause (November #8). The message carries
 * the cause's, so a spec can still check which setting it names.
 */
inline fun shouldBeRejected(block: () -> Any?): ConfigLoadException =
  shouldThrow<ConfigLoadException>(block).also { it.cause.shouldBeInstanceOf<IllegalArgumentException>() }

/**
 * What [start], an embedded agent's start, threw, or null when the agent started, which it then stops, so a start a
 * spec expected to fail leaves no agent running for the specs after it.
 */
internal fun thrownByStart(start: () -> EmbeddedAgentInfo): Throwable? =
  runCatching(start).onSuccess { it.shutdown() }.exceptionOrNull()

// Why a spec that checks how options resolve can't run in this environment: it sets EnvVars variables, which the
// options read ahead of a config file, an in-memory config, and -D, as a developer's .env sets them for every Test task
// (configureDotEnv in build.gradle.kts). Null when it sets none, as in CI.
private fun environmentOverride(): String? =
  EnvVars.entries
    .filter { it.valueIn(System::getenv) != null }
    .ifEmpty { null }
    ?.let { set -> "the environment sets ${set.joinToString { it.name }}, which the options read ahead of a config" }

/**
 * A test's `enabledOrReasonIf` that skips it, saying why, while the environment sets an [EnvVars] variable, as a
 * developer's `.env` does, which the options read ahead of any config.
 */
internal val unlessEnvironmentOverrides: EnabledOrReasonIf =
  { environmentOverride()?.let(Enabled::disabled) ?: Enabled.enabled }

/**
 * Has every test of this spec reported as ignored, saying why, while the environment sets an [EnvVars] variable, so a
 * spec of how options resolve is skipped on a developer's machine rather than failing for the developer's settings.
 * An extension, as Kotest 6.2.7 never reads a spec's `defaultTestConfig.enabledOrReasonIf`.
 */
internal fun TestConfiguration.skipWhileEnvironmentOverrides() {
  environmentOverride()?.also { reason -> extension { TestResult.Ignored(reason) } }
}

// Writes [contents] to a temp file with [suffix], runs [block] with its path, and deletes it.
private fun <T> withConfigFile(
  contents: String,
  suffix: String = ".conf",
  block: (String) -> T,
): T {
  val file = createTempFile("test-config", suffix).toFile().apply { writeText(contents.trimIndent()) }
  try {
    return block(file.absolutePath)
  } finally {
    file.delete()
  }
}
