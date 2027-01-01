package io.prometheus.agent

import io.prometheus.common.AgentToken
import io.prometheus.common.ConfigLoadException
import io.prometheus.common.EnvVars
import io.prometheus.common.TlsMaterial
import io.prometheus.common.Utils.parseEndpointList

// A variable EmbeddedAgentConfig.Builder.fromEnvironment reads, the setting it sets, by its key under agent, and the
// agent's own variable for that setting, which takes precedence over it when set.
internal enum class EnvironmentSetting(
  val variable: String,
  val key: String,
  private val agentVariable: EnvVars,
) {
  PROXY("PROMETHEUS_PROXY", "proxy.endpoints", EnvVars.PROXY_HOSTNAME),
  TOKEN("PROMETHEUS_AGENT_TOKEN", "agentToken", EnvVars.AGENT_TOKEN),
  CERT("PROMETHEUS_PROXY_CERT", "tls.trustCertCollectionPem", EnvVars.TRUST_CERT_COLLECTION_PEM),
  AUTHORITY("PROMETHEUS_PROXY_AUTHORITY", "tls.overrideAuthority", EnvVars.OVERRIDE_AUTHORITY),
  ;

  // What the agent throws for [value] in this setting as it starts, its message in the agent's words, or null when it
  // takes it: an endpoint it can't parse, a token with a character a gRPC header can't carry, or a certificate it can't
  // read, checked as the agent checks them. It takes any other token, and any authority, as it starts: the proxy
  // refuses a wrong token once the agent connects, and a wrong authority fails the TLS handshake. The message quotes an
  // endpoint it can't parse, as the agent's parser does, but never holds a certificate or a token.
  //
  // Only an IllegalArgumentException is the value's, what the checks throw for a value they refuse, as
  // BaseOptions.failOnInvalidConfig reads the agent's own check of the same material. Anything else, such as a
  // NoClassDefFoundError from a Netty at the wrong version, is the runtime's, so it propagates, rather than naming a
  // variable that's fine (December 16 review, #43).
  fun rejection(value: String): IllegalArgumentException? =
    try {
      when (this) {
        PROXY -> {
          val _ = parseEndpointList(value, DEFAULT_PORT)
        }

        CERT -> {
          TlsMaterial.checkTrustCollection(TRUST_SETTING, value)
        }

        TOKEN -> {
          val _ = AgentToken.of(key, value)
        }

        AUTHORITY -> {}
      }
      null
    } catch (e: IllegalArgumentException) {
      e
    }

  // Whether the agent's own variable, read with [env], sets this setting, so the agent uses its value, not the one
  // fromEnvironment read: any value of it, an empty one included, as the agent reads its variables, but a blank
  // PROXY_HOSTNAME, which names no proxy (EnvVars.valueIn)
  private fun agentVariableSets(env: (String) -> String?): Boolean = agentVariable.valueIn(env) != null

  // Whether a setting() of [key], under agent, replaces this setting's value in the tree: a setting of its key, or of a
  // section it's in, such as tls, which replaces the whole section.
  fun shadowedBy(key: String): Boolean = this.key == key || this.key.startsWith("$key.")

  companion object {
    // The port the agent gives an endpoint without one; it plays no part in whether an endpoint parses.
    private const val DEFAULT_PORT = 50051

    // The setting the agent names when it can't read a trust collection given as PEM.
    private const val TRUST_SETTING = "trustCertCollectionPem"

    /**
     * Throws [ConfigLoadException] for the first of [read], the values fromEnvironment set that nothing has set since,
     * that the agent would refuse as it starts, naming the variable it came from, the setting, and why, in the agent's
     * words. A setting the agent's own variable sets, read with [env], is the agent's to check, as it uses that value.
     */
    fun check(
      read: Map<EnvironmentSetting, String>,
      env: (String) -> String?,
    ) {
      read.forEach { (setting, value) ->
        if (!setting.agentVariableSets(env))
          setting.rejection(value)?.also { e ->
            val why = e.message ?: e.javaClass.name
            throw ConfigLoadException(
              "Invalid configuration: ${setting.variable}, read by fromEnvironment() for agent.${setting.key}: $why",
              e,
            )
          }
      }
    }
  }
}
