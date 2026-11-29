/*
 * Copyright © 2026 Paul Ambrose
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.prometheus.agent.dashboard

import io.prometheus.agent.dashboard.AgentDashboardHtml.MAX_PATH_ROWS
import io.prometheus.agent.dashboard.AgentDashboardHtml.PATH_LIST_ID
import io.prometheus.agent.dashboard.AgentDashboardHtml.DETAIL_ID
import io.prometheus.agent.dashboard.AgentDashboardHtml.PATH_ATTR
import io.prometheus.agent.dashboard.AgentDashboardHtml.PATH_ROW_ID_PREFIX
import io.prometheus.agent.dashboard.AgentDashboardHtml.STATE_ATTR
import io.prometheus.agent.dashboard.AgentDashboardHtml.led
import io.prometheus.agent.dashboard.AgentDashboardHtml.selectionHref
import io.prometheus.agent.dashboard.AgentDashboardHtml.stateTag
import io.prometheus.agent.dashboard.AgentScrapesHtml.scrapesLine
import io.prometheus.common.dashboard.DashboardPage.DASH
import io.prometheus.common.dashboard.DashboardPage.MATCH_COUNT_ATTR
import io.prometheus.common.dashboard.RowFilter
import io.prometheus.common.dashboard.RowFilter.Companion.pathAsShown
import io.prometheus.common.dashboard.TableColumn
import kotlinx.html.DIV
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.span
import kotlinx.html.stream.createHTML

/**
 * The agent dashboard's Paths view list: a row for each path matching the search, at most
 * [AgentDashboardHtml.MAX_PATH_ROWS], so an agent with thousands of discovered paths doesn't draw them all on every
 * push, and a "Showing N of M" line when more match than are drawn.
 */
internal object AgentPathListHtml {
  /** The Paths view's list region as a push carries it. */
  fun pathListMarkup(
    snapshot: AgentSnapshot,
    view: AgentView,
    routeBase: String,
  ): String =
    createHTML().div("md-list") { pathListInner(snapshot, view.selectedPath, routeBase, view.filter, oob = true) }

  // What a path's row in the list shows, for the column guide: the list has no header row, so these name its parts.
  val PATH_COLUMNS =
    listOf(
      TableColumn(
        label = "Path",
        help =
          "The path Prometheus scrapes at the proxy, with a light for whether the proxy routes it here and a tag " +
          "for a state that isn't registered.",
      ),
      TableColumn(
        label = "Source",
        help = "Where the agent got the path, its config or its discovery file, and its target.",
      ),
      TableColumn(label = "Scrapes", help = "How the path's latest scrapes went, newest first."),
    )

  fun DIV.pathListInner(
    snapshot: AgentSnapshot,
    selectedPath: String?,
    routeBase: String,
    filter: RowFilter,
    oob: Boolean,
  ) {
    attributes["id"] = PATH_LIST_ID
    if (oob) attributes["hx-swap-oob"] = "true"
    val total = snapshot.paths.size
    val matching = if (filter.isActive) snapshot.paths.filter(filter::matches) else snapshot.paths
    val shown = matching.take(MAX_PATH_ROWS)
    attributes[MATCH_COUNT_ATTR] = "Showing ${shown.size} of $total paths"
    div("md-head") {
      span { +"Paths" }
      span { +if (filter.isActive) "${matching.size} of $total" else "$total" }
    }
    val notice =
      when {
        total == 0 -> "No paths configured or discovered"
        matching.isEmpty() -> "No path matches the filter"
        else -> null
      }
    if (notice != null) {
      div("empty") { +notice }
      return
    }
    if (matching.size > shown.size) {
      div("match-count") { +"Showing ${shown.size} of ${matching.size} paths; search to narrow" }
    }
    shown.forEach { pathRow(it, snapshot.pathHistorySize, selectedPath, routeBase) }
  }

  private fun DIV.pathRow(
    path: AgentPathView,
    historySize: Int,
    selectedPath: String?,
    routeBase: String,
  ) {
    button(classes = "md-row") {
      attributes["id"] = "$PATH_ROW_ID_PREFIX${path.path}"
      attributes["hx-get"] = selectionHref(routeBase, path.path)
      attributes["hx-target"] = "#$DETAIL_ID"
      // outerHTML, so the returned #detail replaces the old one in place rather than nesting inside it.
      attributes["hx-swap"] = "outerHTML"
      attributes["hx-push-url"] = "true"
      attributes[PATH_ATTR] = path.path
      attributes[STATE_ATTR] = path.state.name.lowercase()
      if (path.path == selectedPath) attributes["aria-current"] = "true"
      span {
        span(led(path.state == PathState.REGISTERED)) {}
        +"/${path.path}"
        stateTag(path.state)
      }
      span("host") { +listOf(path.source.name.lowercase(), path.url.ifEmpty { DASH }).joinToString(" · ") }
      scrapesLine(path, historySize)
    }
  }
}

/**
 * Whether the Paths view shows [path]: its path with its slash, its target, and its name are what it shows, and it is a
 * problem when the proxy refused it or it is retrying.
 */
internal fun RowFilter.matches(path: AgentPathView): Boolean =
  matches(path.state == PathState.REFUSED || path.state == PathState.RETRYING) {
    listOf(pathAsShown(path.path), path.url, path.name)
  }
