package io.prometheus.common.dashboard

import io.ktor.http.Parameters
import io.ktor.http.encodeURLParameter
import io.ktor.http.parseQueryString
import io.prometheus.common.AgentValues
import io.prometheus.common.dashboard.DashboardPage.PROBLEMS_ON
import io.prometheus.common.dashboard.DashboardPage.PROBLEMS_PARAM
import io.prometheus.common.dashboard.DashboardPage.QUERY_PARAM

/**
 * Which rows a dashboard's filtered table shows, the proxy's Paths and Activity views' and the agent's Activity view's:
 * those matching a search, and optionally only the problems. Each dashboard says how a row of its own matches, by what
 * the row shows and whether it is a problem ([matches]).
 *
 * Applied on the server, to the table each push renders, rather than in the browser: the push brings the whole table
 * every refresh, so a filter applied to the page would be undone by the next frame. It lives in the page's URL
 * (`/paths?q=team-a&problems=1`), so a filtered view can be bookmarked or shared, and reaches the server two ways,
 * both read by [of]: the URL a page is opened at, and that URL's query in each WebSocket message, so a change applies
 * at once without a reload.
 *
 * @param query matched case-insensitively against what a row shows, as it shows it: a path with its slash
 *   ([pathAsShown]), and on the proxy's dashboard an agent by its label
 * @param problemsOnly keep only the problems, the rows an operator has to act on
 */
internal data class RowFilter(
  val query: String = "",
  val problemsOnly: Boolean = false,
) {
  /** Whether any row could be hidden, which is when the table says how many it shows. */
  val isActive: Boolean get() = query.isNotEmpty() || problemsOnly

  /**
   * Whether a row is shown: one that is a problem, [isProblem], if only problems are kept, and that shows the query in
   * one of its [fields], what the row shows, if there is one.
   */
  fun matches(
    isProblem: Boolean,
    fields: () -> List<String>,
  ): Boolean =
    (!problemsOnly || isProblem) && (query.isEmpty() || fields().any { it.contains(query, ignoreCase = true) })

  /**
   * The filter as the query of a view's URL, `?q=team%20a&problems=1`, as the page's search writes it there
   * (dashboard.js's applyFilter): its text percent-encoded, a space as `%20`, so browser text reaches a URL attribute
   * only encoded; empty for no filter. A link to a row of a filtered view carries it, so selecting the row keeps the
   * filter, in the URL htmx pushes and in what the page sends back.
   */
  fun urlQuery(): String =
    listOfNotNull(
      query.ifEmpty { null }?.let { "$QUERY_PARAM=${it.encodeURLParameter()}" },
      if (problemsOnly) "$PROBLEMS_PARAM=$PROBLEMS_ON" else null,
    ).joinToString("&").let { if (it.isEmpty()) it else "?$it" }

  companion object {
    val NONE = RowFilter()

    /**
     * A path as a filtered table's row shows it, with the slash the proxy's URL and Prometheus give it, and so as a
     * search matches it: a search for `/payments_metrics`, as an operator copies it, matched nothing when the rows
     * were matched by the path without its slash.
     */
    fun pathAsShown(path: String): String = "/$path"

    // A search box's worth: the query is browser input, on a port that may have no auth, matched against every row each
    // push.
    internal const val MAX_QUERY_LENGTH = 200

    /** A filter from browser input, which may be absent, padded, or longer than any search needs. */
    fun of(
      query: String?,
      problemsOnly: Boolean,
    ) = RowFilter(AgentValues.truncate(query.orEmpty().trim(), MAX_QUERY_LENGTH), problemsOnly)

    /** A filter from a URL's query parameters, as the search form writes them. */
    fun of(parameters: Parameters) = of(parameters[QUERY_PARAM], parameters[PROBLEMS_PARAM] == PROBLEMS_ON)

    /**
     * Reads `{"search": "?q=team-a&problems=1"}`, the query of the page's URL, which holds the view's filter, from a
     * session message, defaulting to [NONE].
     *
     * The URL's own query rather than fields of its own, so the filter has one format, which the view's route reads
     * too. Same contract as [DashboardMessage.selection]: anything unexpected -- garbage, a missing field, a value of
     * the wrong type, or a query that won't decode -- resolves to no filter rather than throwing inside the WebSocket
     * loop.
     */
    fun fromMessage(text: String): RowFilter =
      DashboardMessage.search(text)
        ?.let { runCatching { of(parseQueryString(it.removePrefix("?"))) }.getOrNull() }
        ?: NONE
  }
}
