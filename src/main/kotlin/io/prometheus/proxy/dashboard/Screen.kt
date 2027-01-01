package io.prometheus.proxy.dashboard

import io.prometheus.common.Utils.sanitizeUrl
import java.net.URI
import java.net.URISyntaxException

/**
 * A screen the proxy's `/screens` page shows in a tab beside the proxy's own dashboard, one entry of
 * `proxy.dashboard.screens`: an agent's dashboard, Prometheus, Grafana, or any page that allows framing.
 *
 * Parsed once, at startup ([parseAll]), so a list the page can't use fails startup, naming the entry, rather than
 * putting a broken or misleading tab on the page.
 */
internal data class Screen(
  /** The screen's id in links into the page (`/screens#<id>`), from its [name] ([idOf]). */
  val id: String,
  /** The tab's title. */
  val name: String,
  /** The screen's address, which links into it resolve against. */
  val url: String,
  /** The path the screen opens on, appended to [url], or empty to open on the url itself. */
  val start: String,
  /**
   * The path the page checks the screen answers at, appended to [url], or empty to check the url itself: for a tool
   * that refuses a `HEAD` of its url, as Prometheus does of its pages, which the browser logs as an error each round.
   */
  val probe: String = "",
  /**
   * For an agent's screen, shown through the proxy, the id its agent's name gives ([idOf]), which a link into the page
   * names it by, since its [id] holds the launch ID, new each time the agent starts; empty for a listed screen.
   */
  val alias: String = "",
  /**
   * For an agent's screen, the auth identity its agent registered as, as the dashboard names one ([identityLabel]),
   * which its tooltip and frame title give, and which a new launch of its agent must have to take it over; empty for a
   * listed screen, and with agent auth off.
   */
  val identity: String = "",
  /**
   * For an agent's screen, what a new launch of its agent must share to take it over: its agent's name and the name of
   * its agent's identity, as a JSON array; empty for an agent with no name, and for a listed screen. The name itself,
   * not its [alias], which drops all but letters a to z and digits, so `web.1` and `web_1` share one and `京都` has none;
   * and the identity's own name, not [identity], its label, which the shared token shares with an identity named so.
   */
  val namesake: String = "",
) {
  /**
   * Where the screen opens: its [url] and its [start] with one slash between, which the page loads first and its Open
   * in a tab link starts at.
   */
  val startUrl: String get() = joined(start)

  /** Where the page checks the screen answers: its [url] and its [probe] with one slash between, as [startUrl] is. */
  val probeUrl: String get() = joined(probe)

  // The url and [path], a path on it or a query, with one slash between.
  private fun joined(path: String) = if (path.startsWith("/")) url.trimEnd('/') + path else url + path

  /** How the startup log names the screen: by its name, with where it opens, its url masked as every logged URL is. */
  val logged: String get() = "$name (${sanitizeUrl(startUrl)})"

  /** How the Settings view shows where the screen is: its url, masked, and the path it opens on, if any. */
  val shown: String get() = sanitizeUrl(url) + if (start.isEmpty()) "" else " (opens ${sanitizeUrl(start)})"

  /** One `proxy.dashboard.screens` entry, apart from the generated `ConfigVals` type so [parseAll] is unit-testable. */
  data class Entry(
    val name: String,
    val url: String = "",
    val start: String = "",
    val probe: String = "",
  )

  companion object {
    /** The id of the proxy's own tab, which every page has first. */
    const val PROXY_ID = "proxy"

    /** The id of the All layout's grid in links into the page. */
    const val ALL_ID = "all"

    /**
     * What an agent's tab id starts with, before its launch ID, with `proxy.dashboard.agentScreens` on: a dot, which
     * [idOf] never gives, so an agent's tab and a listed screen's never share an id.
     */
    const val AGENT_ID_PREFIX = "agent."

    /** The tab id of the agent of [launch]. */
    fun agentId(launch: String) = AGENT_ID_PREFIX + launch

    /** The most screens a page lists, beside the proxy's own. */
    const val MAX_SCREENS = 32

    /** The longest name a screen may have. */
    const val MAX_NAME_LENGTH = 64

    private const val SETTING = "proxy.dashboard.screens"

    private val NOT_ID = Regex("[^a-z0-9]+")

    // The ids the page keeps for itself, which neither a listed screen nor an agent's name can take.
    private val RESERVED_IDS: Set<String> = [PROXY_ID, ALL_ID]

    private val SCHEMES: Set<String> = ["http", "https"]

    /** A screen's id: its [name] in lowercase, each run of other characters than letters and digits a dash, trimmed. */
    fun idOf(name: String): String = name.lowercase().replace(NOT_ID, "-").trim('-')

    /**
     * The id an agent's screen answers to in links into the page, from its agent's [name], as a listed screen's id
     * comes from its own ([idOf]); empty for a name that gives none, or one the page keeps for itself.
     */
    fun aliasOf(name: String): String = idOf(name).takeUnless { it in RESERVED_IDS }.orEmpty()

    /**
     * Parses each of [entries], in order, refusing a list the page couldn't use: a blank or overlong name, a name
     * giving no id, an id another screen has or the page keeps for itself, a url that isn't an absolute http or
     * https URL or that carries a username or password, a start or a probe that doesn't begin with `/` or `?`, or more
     * than [MAX_SCREENS] screens.
     *
     * @throws IllegalArgumentException naming the screen and what is wrong with it
     */
    fun parseAll(entries: List<Entry>): List<Screen> {
      val names = mutableMapOf<String, String>()
      val screens =
        entries.mapIndexed { index, entry ->
          require(entry.name.isNotBlank()) { "$SETTING entry ${index + 1} has a blank name" }
          parse(entry).also { screen ->
            val other = names.putIfAbsent(screen.id, entry.name)
            require(other == null) { "${entry.described} has the id '${screen.id}', as '$other' does" }
          }
        }
      require(screens.size <= MAX_SCREENS) { "$SETTING lists ${screens.size} screens; at most $MAX_SCREENS" }
      return screens
    }

    private fun parse(entry: Entry): Screen {
      val id = idOf(entry.name)
      require(id.isNotEmpty()) { "${entry.described} has no letter or digit for its id" }
      require(entry.name.length <= MAX_NAME_LENGTH) {
        "${entry.described} has a name longer than $MAX_NAME_LENGTH characters"
      }
      require(id != PROXY_ID) { "${entry.described} has the id '$id', which the page keeps for its own tab" }
      require(id != ALL_ID) { "${entry.described} has the id '$id', which the page keeps for its grid" }
      requireWebUrl(entry)
      requirePathOnUrl(entry, "start", entry.start)
      requirePathOnUrl(entry, "probe", entry.probe)
      return Screen(id = id, name = entry.name, url = entry.url, start = entry.start, probe = entry.probe)
    }

    // A [path] appended to the screen's url, its [key]: empty, or a path or a query, so it stays on the url's host.
    private fun requirePathOnUrl(
      entry: Entry,
      key: String,
      path: String,
    ) = require(path.isEmpty() || path[0] in "/?") {
      "${entry.described} has a $key that doesn't begin with / or ?: $path"
    }

    // An absolute http or https URL with a host, and no user info, which the page's HTML would show to anyone who can
    // read the dashboard. The authority is checked for an @ as well as the parsed user info, which a host the URI class
    // can't parse as a server, such as one with an underscore, leaves null.
    private fun requireWebUrl(entry: Entry) {
      require(entry.url.isNotEmpty()) { "${entry.described} has no url; is the variable it reads set?" }
      val uri =
        try {
          URI(entry.url)
        } catch (e: URISyntaxException) {
          throw IllegalArgumentException(entry.notWebUrl, e)
        }
      val authority = uri.rawAuthority.orEmpty()
      require(uri.scheme?.lowercase() in SCHEMES && hasHost(authority)) { entry.notWebUrl }
      require(uri.rawUserInfo == null && '@' !in authority) {
        "${entry.described} has a username or password in its url, which the page would show to anyone who can " +
          "read the dashboard"
      }
    }

    // Whether a URL's authority names a host: not empty, and not a port alone, as in http://:8080, whose host the URI
    // class leaves null, as it does a host it can't parse as a server, such as one with an underscore, which is a host.
    private fun hasHost(authority: String) = authority.isNotEmpty() && !authority.startsWith(':')

    // How a refusal names the screen.
    private val Entry.described: String get() = "$SETTING screen '$name'"

    private val Entry.notWebUrl: String get() = "$described has a url that isn't an absolute http or https URL: $url"
  }
}
