package io.prometheus.common.dashboard

import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.response.header
import io.prometheus.common.Utils.sha256
import java.util.Base64

/**
 * The headers every response of a dashboard carries for its browser's protection, application-wide: a page, a fragment,
 * an action's result, an asset, a refusal, a redirect, an error page, and the WebSocket's handshake.
 *
 * - `Content-Security-Policy`: scripts only from the dashboard's own origin, which serves only its versioned assets,
 *   and the inline scripts whose hashes it names ([INLINE_SCRIPTS]), so no markup a page is handed can run a script.
 *   Relayed pages draw text an agent chose, and htmx runs a `<script>` it swaps in, so a slip in their escaping would
 *   otherwise run an agent's script as the proxy's dashboard. No eval either, which htmx needs only for attributes no
 *   page has (`hx-on`, `js:` values, and trigger filters); no plugins; no `<base>`; and no form posting elsewhere. With
 *   framing other than [Framing.ANY], its `frame-ancestors` too.
 * - `X-Frame-Options`, with framing other than [Framing.ANY]: the rule `frame-ancestors` gives, for a browser that
 *   predates it, so another site's page can't lay itself over the dashboard's and steer a viewer's clicks, the
 *   WebSocket and the actions passing the Origin check as the dashboard's own.
 * - `X-Content-Type-Options: nosniff`, so a browser takes a response for no type but the one it names.
 * - `Referrer-Policy: same-origin`, so a link to another site, as the Links column's, doesn't tell it the page's URL,
 *   with its agent, path, and search.
 *
 * The policy names no `default-src`, which would refuse what the pages do: the stylesheets use inline styles and
 * `data:` images, and the proxy's screens page frames, and probes, the tools of other origins an operator lists. A
 * script is what an injection needs, and that the policy refuses.
 */
internal object SecurityHeaders {
  /** The inline scripts the dashboards' pages carry, which the policy lets run by their hashes. */
  val INLINE_SCRIPTS: List<String> = [DashboardPage.THEME_SCRIPT, LoginHtml.KEEP_HASH_SCRIPT]

  /** What the policy says, but for `frame-ancestors`, the same on every dashboard. */
  val SCRIPT_POLICY =
    "script-src 'self' ${INLINE_SCRIPTS.joinToString(" ") { hashSource(it) }}; " +
      "object-src 'none'; base-uri 'none'; form-action 'self'"

  /** The `Content-Security-Policy` of a dashboard with [framing]. */
  fun policy(framing: Framing): String = listOfNotNull(SCRIPT_POLICY, framing.frameAncestors).joinToString("; ")

  /**
   * The plugin that adds the headers to every response of a dashboard with [framing]. A response with a policy of its
   * own, as a brand mark's, gets this one beside it, since a browser enforces every policy a response carries. Each
   * header is added once, however many times the response is answered: StatusPages answers a bare 404 again.
   */
  fun plugin(framing: Framing) =
    createApplicationPlugin("DashboardSecurityHeaders") {
      val headers =
        listOfNotNull(
          CONTENT_SECURITY_POLICY to policy(framing),
          framing.xFrameOptions?.let { X_FRAME_OPTIONS to it },
          CONTENT_TYPE_OPTIONS to NOSNIFF,
          REFERRER_POLICY to SAME_ORIGIN,
        )
      onCallRespond { call ->
        headers.forEach { (name, value) ->
          if (value !in call.response.headers.values(name)) call.response.header(name, value)
        }
      }
    }

  // A CSP source that lets the inline script [script] run, by its SHA-256.
  private fun hashSource(script: String) = "'sha256-${Base64.getEncoder().encodeToString(sha256(script))}'"

  const val CONTENT_SECURITY_POLICY = "Content-Security-Policy"
  private const val X_FRAME_OPTIONS = "X-Frame-Options"
  private const val CONTENT_TYPE_OPTIONS = "X-Content-Type-Options"
  private const val REFERRER_POLICY = "Referrer-Policy"
  private const val NOSNIFF = "nosniff"
  private const val SAME_ORIGIN = "same-origin"
}
