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

package io.prometheus.proxy.dashboard

import io.prometheus.common.dashboard.RowFilter
import io.prometheus.agent.dashboard.AgentView as AgentPageView

/**
 * What a page of the proxy's dashboard shows: one of the proxy's own views ([ProxyView]), or a relayed agent's page
 * ([RelayView]), which the proxy's dashboard serves for the agent at `<base>/agent-dashboard/<launch>`.
 */
internal sealed interface ProxyPageView

/**
 * What a session's page shows: its layout and the agent selected in it, from the browser's latest message, and that
 * message's [seq], the count of messages the page had sent.
 *
 * One value rather than separate fields, so a push reads all of them at once. Read separately, a push racing the
 * first message could pair its layout with the selection from before it, and render the detail pane with nothing
 * selected -- the flash a null view exists to prevent.
 *
 * Every frame is stamped with [seq], and the page drops a frame stamped below the count it has sent (see
 * ProxyDashboardHtml.pushFragment). That closes the race between a row click and the push loop: a tick rendered from
 * the previous selection can reach the browser after the click's own swap, and without the stamp it put the previous
 * agent back in the detail pane until the next frame.
 *
 * A data class, as the agent's view is, so a message that repeats what the page shows pushes nothing (see
 * DashboardServer.readViews).
 */
internal data class ProxyView(
  val layout: DashboardLayout,
  val selectedId: String?,
  val seq: Long,
  val filter: RowFilter,
) : ProxyPageView

/**
 * A relayed agent's page on the proxy's dashboard: the agent's [launch], from the page's route, never its messages,
 * and what the page's browser says it shows, as on the agent's own dashboard, null until it says. A launch ID the
 * proxy can't accept is empty, which names no agent the registry holds.
 */
internal data class RelayView(
  val launch: String,
  val agent: AgentPageView?,
) : ProxyPageView
