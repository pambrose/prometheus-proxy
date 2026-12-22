package io.prometheus.agent

/**
 * A variable other programs read too, set for a whole machine or container, that says how to get out through its HTTP
 * proxy. They aren't `EnvVars`, which are the agent's own and take precedence over its config: these apply only where
 * the config says nothing.
 */
internal enum class HttpProxyVariable {
  /** The HTTP proxy for a connection that has to be tunneled, as TLS and gRPC do, not one that is itself HTTPS. */
  HTTPS_PROXY,

  /** The hosts reached without it, as [NoProxy] reads them. */
  NO_PROXY,
  ;

  /** The variable's names, each program's choice of case: the capitals are read first, as Go's programs do. */
  val names: List<String> get() = [name, name.lowercase()]

  /** The name that's set, and its value, as [env] gives them, or null when neither is; a blank value is unset. */
  fun valueIn(env: (String) -> String?): Pair<String, String>? =
    names.firstNotNullOfOrNull { name -> env(name)?.takeUnless { it.isBlank() }?.let { name to it } }
}
