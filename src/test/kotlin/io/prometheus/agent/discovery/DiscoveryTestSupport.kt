package io.prometheus.agent.discovery

/** Shared builder for discovery-file content, so the format under test is defined in one place. */
internal object DiscoveryTestSupport {
  /** A one-entry `paths = [...]` discovery-file body; `name` mirrors `path` and `labels` defaults. */
  fun discoveryPathsHocon(
    path: String,
    url: String,
  ): String = discoveryPathsHocon(path to url)

  /** A `paths = [...]` discovery-file body with one entry per (path, url) pair, formatted as above. */
  fun discoveryPathsHocon(vararg entries: Pair<String, String>): String =
    entries.joinToString(", ", prefix = "paths = [ ", postfix = " ]") { (path, url) ->
      """{ name = "$path", path = "$path", url = "$url" }"""
    }
}
