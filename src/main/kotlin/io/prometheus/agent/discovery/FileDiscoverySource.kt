package io.prometheus.agent.discovery

import com.typesafe.config.ConfigException
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigIncludeContext
import com.typesafe.config.ConfigIncluder
import com.typesafe.config.ConfigIncluderClasspath
import com.typesafe.config.ConfigIncluderFile
import com.typesafe.config.ConfigIncluderURL
import com.typesafe.config.ConfigObject
import com.typesafe.config.ConfigParseOptions
import com.typesafe.config.ConfigResolveOptions
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.common.AgentValues.shownMessage
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.Utils.sanitizeUrl
import java.io.File
import java.net.URL
import io.prometheus.agent.AgentActivityKind
import io.prometheus.agent.AgentActivityLog

/**
 * Reads discovered paths from a local HOCON/JSON file (HOCON is a JSON superset, so either parses).
 *
 * The file holds a `paths` list of `{ name, path, url, labels }` objects; `path` and `url` are
 * required, `name` defaults to `path`, and `labels` defaults to `"{}"`. A missing, unreadable, or
 * malformed file **throws** ([setAllowMissing(false)][ConfigParseOptions.setAllowMissing] makes an
 * absent file an error, not an empty config); a valid file with no `paths` entries returns an empty
 * list.
 *
 * An entry whose `path` or `url` is blank parses but could never register, so it is dropped here and
 * the rest of the file is still read. Dropping it is reported when the set of dropped entries changes,
 * not on every read, since the file is re-read on every reconcile.
 *
 * The file's writer needs only to write it, so it gets nothing more of the agent: an `include` of any kind fails the
 * read ([RefusingIncluder]), and a substitution resolves only against the file's own values, never an environment
 * variable, so the file can't pull in the agent's config or its token, nor have the agent fetch a URL as it reads.
 *
 * @param filePath path to the discovery file (from `agent.discovery.file.path`)
 */
internal class FileDiscoverySource(
  private val filePath: String,
  // The agent dashboard's activity feed, when the dashboard is on, told of the entries a read skips when they change.
  private val activityLog: AgentActivityLog? = null,
) : PathDiscoverySource,
  SkippedEntryReporter {
  // What the last read dropped, so the same bad file is reported once -- as AgentPathManager does for the paths a
  // proxy rejects -- and so the agent's debug page and dashboard can show them. Written only by the discovery
  // coroutine, which polls this source one read at a time. Volatile, since the debug page and the dashboard read it
  // from other threads.
  @Volatile
  private var reportedUnusable: Set<DiscoveredPath> = []

  override val skippedEntries: List<DiscoveredPath> get() = reportedUnusable.toList()

  init {
    require(filePath.isNotEmpty()) { "Discovery file path is empty" }
  }

  override fun read(): List<DiscoveredPath> {
    // setAllowMissing(false): a missing file throws instead of yielding an empty config, so it is
    // never mistaken for a valid-but-empty file (which would tear down every discovered path).
    // resolve(): parseFile() leaves substitutions unevaluated, so ${...} would throw NotResolved on
    // the first getString() below. A no-op for files that use no substitutions. noSystem() resolves them against the
    // file alone: with the environment, ${AGENT_TOKEN} in a url's path sent the token to the writer's host.
    val config = ConfigFactory.parseFile(File(filePath), PARSE_OPTIONS).resolve(ConfigResolveOptions.noSystem())
    val elements = if (config.hasPath(PATHS_KEY)) config.getConfigList(PATHS_KEY) else emptyList()
    val entries =
      elements.map { element ->
        val path = element.getString("path") // required; a missing field throws (malformed)
        DiscoveredPath(
          name = if (element.hasPath("name")) element.getString("name") else path,
          path = path,
          url = element.getString("url"), // required
          labels = if (element.hasPath("labels")) element.getString("labels") else "{}",
        )
      }
    val (usable, unusable) = entries.partition { it.usable }
    reportUnusable(unusable)
    return usable
  }

  // Reports what this read dropped, but only when that set changes, since the file is re-read every reconcile.
  private fun reportUnusable(unusable: List<DiscoveredPath>) {
    val dropped = unusable.toSet()
    if (dropped == reportedUnusable)
      return
    val fixed = reportedUnusable.isNotEmpty() && dropped.isEmpty()
    reportedUnusable = dropped
    if (fixed) {
      logger.info { "Every discovery entry in $filePath has a single-segment path and a url again" }
    } else if (dropped.isNotEmpty()) {
      // The file's writer chose each value, so the log line, as the feed's copy, shows each escaped and cut: a path
      // holding a line break, which is why such an entry is skipped, forged lines in the log (December 16 #28).
      val described = dropped.map { "(path='${shownValue(it.path)}', url='${shownMessage(sanitizeUrl(it.url))}')" }
      logger.warn { "Skipping ${dropped.size} discovery entries needing a single-segment path and a url: $described" }
      activityLog?.record(
        AgentActivityKind.DISCOVERY_SKIPPED,
        detail = "${dropped.size} entries need a single-segment path and a url: ${described.joinToString(", ")}",
      )
    }
  }

  companion object {
    private val logger = logger {}

    private const val PATHS_KEY = "paths"
    private val PARSE_OPTIONS: ConfigParseOptions =
      ConfigParseOptions.defaults().setAllowMissing(false).setIncluder(RefusingIncluder)
  }
}

/**
 * Fails every `include` in a discovery file: a file's, which could bring in the agent's whole config, a URL's, which
 * would have the agent fetch it as it reads the file, a classpath resource's, and an unqualified one. Typesafe Config
 * hands a `file(…)`, `url(…)`, or `classpath(…)` include to its own includer unless this one takes that kind too, so it
 * takes every kind. The message names the kind, never the target, which the file's writer chose.
 */
internal object RefusingIncluder :
  ConfigIncluder,
  ConfigIncluderFile,
  ConfigIncluderURL,
  ConfigIncluderClasspath {
  override fun withFallback(fallback: ConfigIncluder): ConfigIncluder = this

  override fun include(
    context: ConfigIncludeContext,
    what: String,
  ): ConfigObject = refuse("an include")

  override fun includeFile(
    context: ConfigIncludeContext,
    what: File,
  ): ConfigObject = refuse("an include of a file")

  override fun includeURL(
    context: ConfigIncludeContext,
    what: URL,
  ): ConfigObject = refuse("an include of a URL")

  override fun includeResources(
    context: ConfigIncludeContext,
    what: String,
  ): ConfigObject = refuse("an include of a classpath resource")

  private fun refuse(what: String): Nothing =
    throw ConfigException.Generic("A discovery file can't hold $what; list its paths in the file itself")
}
