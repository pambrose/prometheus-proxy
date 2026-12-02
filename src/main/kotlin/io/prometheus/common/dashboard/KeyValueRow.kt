package io.prometheus.common.dashboard

import kotlinx.html.FlowContent
import kotlinx.html.SPAN
import kotlinx.html.div
import kotlinx.html.span

/**
 * A key–value row (docs/DESIGN.md, Key–Value Row), as the agent's detail panes and both dashboards' Settings views
 * show one: [name], then [value], or what [render] puts in its place, such as a time.
 */
internal fun FlowContent.kv(
  name: String,
  value: String = "",
  render: SPAN.() -> Unit = { +value },
) {
  div("kv") {
    span("k") { +name }
    span("v") { render() }
  }
}
