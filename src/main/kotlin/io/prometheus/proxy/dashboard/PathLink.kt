package io.prometheus.proxy.dashboard

import io.ktor.http.encodeURLParameter
import io.prometheus.proxy.AgentAuthManager.Companion.LEGACY_IDENTITY_NAME
import java.net.URI
import java.net.URISyntaxException

/**
 * A link from each row of the Paths table into another tool, one entry of `proxy.dashboard.links`: its [name], which is
 * the link's text unless it has an [icon], and a URL template whose placeholders each row fills from its path.
 *
 * The proxy can't build such a link itself. Service discovery gives every path the same target, the proxy's own scrape
 * address, and Prometheus drops `__metrics_path__` after relabeling unless a deployment keeps it, so what identifies a
 * path in Prometheus or Grafana is the deployment's choice: usually a label the agent registered the path with, such
 * as a job of its own. The operator says which, in the template.
 *
 * Parsed once, at startup ([parseAll]), so a template the dashboard can't use fails startup rather than putting a
 * broken link on every row, and each push only joins the parsed pieces.
 */
internal class PathLink private constructor(
  /** The link's text, or with an [icon] its tooltip, and the tool its `aria-label` says the path opens in. */
  val name: String,
  /** The brand mark the link shows in place of its [name], or null to show the name. */
  val icon: LinkIcon?,
  // The template cut at its placeholders: literal text gives itself, and a placeholder gives its value for a path,
  // encoded, or null when the path has none.
  private val segments: List<(PathView) -> String?>,
  // The screen of the screens page the link's URL falls under, or null for none.
  private val screen: OnScreen? = null,
) {
  /**
   * This link's URL for [path], or null when the path lacks a value the template needs: a label it didn't register
   * (any label, for a departed path, whose labels went with its entry), an identity, or a serving agent. A link with an
   * empty slot would open the tool somewhere other than the path while looking just like one that works.
   */
  fun urlFor(path: PathView): String? =
    buildString {
      for (segment in segments) append(segment(path) ?: return null)
    }

  /**
   * The link the screens page follows to open this link's URL for [path] in the screen it falls under, beside the
   * proxy's dashboard, `proxy+<id>/<the rest of the URL>`, or null to open it in a new tab: the URL falls under no
   * screen the page lists, the path has no URL ([urlFor]), the page would load another URL in the screen than the
   * link's own ([OnScreen.loads]), or the page would read a `+` in it as the start of a second pane, as it does one a
   * screen's id follows (`splitPanes` in screens.js).
   */
  fun screensLinkFor(path: PathView): String? {
    val on = screen ?: return null
    val url = urlFor(path) ?: return null
    val rest = url.substring(on.urlLength).trimStart('/', '\\')
    return "${Screen.PROXY_ID}+${on.id}/$rest".takeIf { on.loads(rest, url) && !on.splitsPanes(rest) }
  }

  /**
   * A screen a link's URL falls under: its [id], its [url] as the screens page has it, and the [ids] the page reads
   * after a `+` as a second pane's, the listed screens' and the proxy's.
   */
  private class OnScreen(
    val id: String,
    val url: String,
    val ids: Set<String>,
  ) {
    /** How many of a link's characters the screen's url takes: all of it but its trailing slashes ([covers]). */
    val urlLength: Int = url.trimEnd('/').length

    // Whether the url is its scheme and host alone, as http://host:3000/ is, whose path a browser reads as / whether or
    // not the url ends with one.
    private val isOrigin: Boolean = url.substring(0, urlLength).substringAfter(SCHEME_END).none { it in BOUNDARIES }

    // Whether a + in rest has a screen's id after it, alone or before a slash, as the page reads a link (splitPanes).
    fun splitsPanes(rest: String): Boolean =
      rest.indices.any { rest[it] == '+' && rest.substring(it + 1).substringBefore('/') in ids }

    /**
     * Whether the page, given [rest], loads [link] itself: what it joins after the screen's url ([pageUrl]) the same
     * as what the link has there, since the url covers the link's start. A link that adds or drops the url's trailing
     * slash before a query, or a slash before a fragment, would load another URL, which a tool may route elsewhere.
     */
    fun loads(
      rest: String,
      link: String,
    ): Boolean = asBrowserReads(pageUrl(rest).substring(urlLength)) == asBrowserReads(link.substring(urlLength))

    // The URL the page loads in the screen for rest, a link's URL after the url with its leading slashes gone, as
    // screens.js's pathUrl joins them: the url itself for none, the url and rest for a query or a fragment, and
    // otherwise the url without its trailing slashes, a slash, and rest.
    private fun pageUrl(rest: String): String =
      when {
        rest.isEmpty() -> url
        rest[0] in "?#" -> url + rest
        else -> url.trimEnd('/') + "/" + rest
      }

    // What follows the url, as a browser reads it: after a scheme and host alone, a slash for an empty path.
    private fun asBrowserReads(tail: String): String = if (isOrigin && !tail.startsWith('/')) "/$tail" else tail
  }

  /** How the startup log names the link: by its name, and its icon when it has one. */
  val logged: String get() = icon?.let { "$name (${it.slug} icon)" } ?: name

  /** One `proxy.dashboard.links` entry, apart from the generated `ConfigVals` type so [parseAll] is unit-testable. */
  data class Entry(
    val name: String,
    val url: String,
    val icon: String = "",
  )

  companion object {
    private const val LABEL_PREFIX = "label."

    // A placeholder is braces around anything but braces. A brace outside one stays in the URL, which then fails to
    // parse, so PromQL's own braces must be percent-encoded, as a URL needs them to be anyway.
    private val PLACEHOLDER = Regex("""\{([^{}]*)\}""")

    private val SCHEMES: Set<String> = ["http", "https"]

    // How a path fills each placeholder but a label. The legacy proxy.agentToken is an identity in name only, one token
    // every agent shares, so it fills no {identity}.
    private val VALUES: Map<String, (PathView) -> String?> =
      mapOf(
        "path" to { it.path },
        "agent" to { it.servingAgent },
        "identity" to { path -> path.identity.takeUnless { it == LEGACY_IDENTITY_NAME } },
      )

    /**
     * Parses each of [entries], refusing a link the dashboard couldn't render: a blank name, a URL that isn't an
     * absolute http or https URL, a placeholder it doesn't know, a placeholder before the end of the URL's host,
     * where a value an agent supplies could choose the site the link opens, or an icon it doesn't have. A link whose
     * URL falls under one of [screens], the screens page's, opens in that screen there ([screensLinkFor]).
     *
     * @throws IllegalArgumentException naming the link and what is wrong with it
     */
    fun parseAll(
      entries: List<Entry>,
      screens: List<Screen> = [],
    ): List<PathLink> =
      entries.mapIndexed { index, entry ->
        require(entry.name.isNotBlank()) { "proxy.dashboard.links entry ${index + 1} has a blank name" }
        parse(entry, screens)
      }

    private fun parse(
      entry: Entry,
      screens: List<Screen>,
    ): PathLink {
      val template = entry.url
      val placeholders = PLACEHOLDER.findAll(template).toList()
      requireAbsoluteUrl(entry, placeholders)

      val segments =
        buildList<(PathView) -> String?> {
          var start = 0
          for (placeholder in placeholders) {
            literal(template.substring(start, placeholder.range.first))
            val key = placeholder.groupValues[1]
            val value =
              requireNotNull(valueOf(key)) {
                "${entry.described} has an unknown placeholder {$key} in its url; " +
                  "use {path}, {agent}, {identity}, or {label.<name>}"
              }
            // Encoded as a URL component, so a value an agent supplies can't add a path, query, or fragment of its own.
            add { path -> value(path)?.takeIf { it.isNotEmpty() }?.encodeURLParameter() }
            start = placeholder.range.last + 1
          }
          literal(template.substring(start))
        }
      val fixed = template.substring(0, placeholders.firstOrNull()?.range?.first ?: template.length)
      return PathLink(entry.name, iconOf(entry), segments, onScreen(fixed, placeholders.isEmpty(), screens))
    }

    /**
     * The screen of [screens] with the longest url that [fixed], the template's start before its first placeholder,
     * falls under, or null for none. A url covers a link's URL up to a path segment's end, a query, or a fragment, its
     * scheme and host ignoring case; where [fixed] ends with the url itself, only a template with no placeholder
     * ([whole]) falls under it, since a placeholder just after it could continue its last segment.
     */
    private fun onScreen(
      fixed: String,
      whole: Boolean,
      screens: List<Screen>,
    ): OnScreen? {
      val ids = screens.map { it.id }.toSet() + Screen.PROXY_ID
      return screens
        .map { it to it.url.trimEnd('/') }
        .filter { (_, url) -> covers(url, fixed, whole) }
        .maxByOrNull { (_, url) -> url.length }
        ?.let { (screen, _) -> OnScreen(screen.id, screen.url, ids) }
    }

    // Whether a screen's url, its trailing slashes gone, covers a link's fixed start: its scheme and host ignoring
    // case, the rest exactly, and then a boundary, or the link's end.
    private fun covers(
      url: String,
      fixed: String,
      whole: Boolean,
    ): Boolean {
      val hostEnd = url.indexOf('/', url.indexOf(SCHEME_END) + SCHEME_END.length).let { if (it < 0) url.length else it }
      val matches =
        fixed.length >= url.length &&
          fixed.regionMatches(0, url, 0, hostEnd, ignoreCase = true) &&
          fixed.regionMatches(hostEnd, url, hostEnd, url.length - hostEnd)
      return matches && (if (fixed.length == url.length) whole else fixed[url.length] in BOUNDARIES)
    }

    // Where a URL's scheme ends and its host starts.
    private const val SCHEME_END = "://"

    // What may follow a screen's url in a link that falls under it: a path segment, a query, or a fragment.
    private const val BOUNDARIES = "/?#"

    // The entry's icon, matched ignoring case, or null for a blank one, which shows the name.
    private fun iconOf(entry: Entry): LinkIcon? {
      val name = entry.icon.trim()
      if (name.isEmpty()) return null
      return requireNotNull(LinkIcon.of(name)) {
        "${entry.described} has an unknown icon '${entry.icon}'; use ${LinkIcon.slugs}"
      }
    }

    // How a refusal names the link.
    private val Entry.described: String get() = "proxy.dashboard.links link '$name'"

    private fun MutableList<(PathView) -> String?>.literal(text: String) {
      if (text.isNotEmpty()) add { text }
    }

    private fun valueOf(key: String): ((PathView) -> String?)? {
      val label = key.removePrefix(LABEL_PREFIX)
      return when {
        key in VALUES -> VALUES[key]
        key.startsWith(LABEL_PREFIX) && label.isNotEmpty() -> { path -> path.labelValues[label] }
        else -> null
      }
    }

    // Checks the entry's URL with each placeholder replaced by as many x's, so a position in the one is the same
    // position in the other, which is how the last check tells where the host ends.
    private fun requireAbsoluteUrl(
      entry: Entry,
      placeholders: List<MatchResult>,
    ) {
      val filled = PLACEHOLDER.replace(entry.url) { "x".repeat(it.value.length) }
      val uri =
        try {
          URI(filled)
        } catch (e: URISyntaxException) {
          val problem = "has a url that isn't a valid URL (${e.reason})"
          throw IllegalArgumentException("${entry.described} $problem: ${entry.url}", e)
        }
      require(uri.scheme?.lowercase() in SCHEMES && !uri.rawAuthority.isNullOrEmpty()) {
        "${entry.described} has a url that isn't an absolute http or https URL: ${entry.url}"
      }
      val origin = "${uri.scheme}://${uri.rawAuthority}".length
      require(placeholders.none { it.range.first < origin }) {
        "${entry.described} has a placeholder in its url's scheme or host, where a value an agent supplies could " +
          "choose the site the link opens: ${entry.url}"
      }
    }
  }
}
