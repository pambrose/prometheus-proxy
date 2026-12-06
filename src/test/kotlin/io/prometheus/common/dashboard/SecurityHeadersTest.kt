@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common.dashboard

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.prometheus.common.dashboard.LoginHtml.renderLogin
import kotlinx.html.html
import kotlinx.html.stream.createHTML
import java.io.File
import java.security.MessageDigest
import java.util.Base64

/**
 * [SecurityHeaders]: the policy every dashboard response carries, which lets a script run only from the dashboard's own
 * origin or by its hash, so no markup a page is handed can run one, and what it takes of the pages: each inline
 * script's hash, and no htmx feature that needs eval. Every response carrying it, with nosniff and the referrer policy,
 * is `DashboardResponsesTest`'s; that each dashboard page's inline scripts are the theme script alone is
 * `ProxyDashboardHtmlTest`'s, `AgentDashboardHtmlTest`'s, and `ScreensHtmlTest`'s.
 */
class SecurityHeadersTest : StringSpec() {
  init {
    // An inline script runs only while the policy names its hash: one added to a page, or changed, without its hash
    // would stop running, with no error but the browser's console's, the stored theme no longer applied before the
    // page draws, or a login losing the link's hash.
    "the policy should name the hash of each inline script the pages render" {
      val login = createHTML().html { renderLogin(LoginHtml.Form("Responses", "/dashboard", "/dashboard", "", null)) }

      val scripts = inlineScripts(login)
      scripts.shouldNotBeEmpty()
      (scripts - SecurityHeaders.INLINE_SCRIPTS).shouldBeEmpty()
      SecurityHeaders.INLINE_SCRIPTS shouldBe [DashboardPage.THEME_SCRIPT, LoginHtml.KEEP_HASH_SCRIPT]
      SecurityHeaders.SCRIPT_POLICY.split("; ").first() shouldBe
        "script-src 'self' ${SecurityHeaders.INLINE_SCRIPTS.joinToString(" ") { sha256Source(it) }}"
    }

    "the policy should refuse eval, plugins, a base, and posting a form elsewhere, and add framing's rule" {
      SecurityHeaders.SCRIPT_POLICY.split("; ").drop(1) shouldBe
        ["object-src 'none'", "base-uri 'none'", "form-action 'self'"]
      Framing.entries.associateWith { SecurityHeaders.policy(it) } shouldBe
        mapOf(
          Framing.ANY to SecurityHeaders.SCRIPT_POLICY,
          Framing.SAME_ORIGIN to "${SecurityHeaders.SCRIPT_POLICY}; frame-ancestors 'self'",
          Framing.NONE to "${SecurityHeaders.SCRIPT_POLICY}; frame-ancestors 'none'",
        )
    }

    // htmx compiles an hx-on attribute, a js: value, a javascript: action, and a trigger's [filter] with new Function,
    // which the policy refuses, as it refuses eval: a page that used one would stop doing what it did.
    "no dashboard markup or script should use an htmx feature that needs eval" {
      val sources =
        DASHBOARD_SOURCES.flatMap { dir -> File(dir).walk().filter { it.isFile && it.extension == "kt" }.toList() }
          // The policy's own file, which names what it refuses.
          .filter { it.name != "SecurityHeaders.kt" }
          .associate { it.path to it.readText() } +
          DashboardAssets.FILES.associateWith { file ->
            javaClass.classLoader.getResource("io/prometheus/dashboard/$file").shouldNotBeNull().readText()
          }

      sources.keys.shouldNotBeEmpty()
      sources.filterValues { EVAL_FEATURES.containsMatchIn(it) }.keys.shouldBeEmpty()
    }
  }

  private companion object {
    val DASHBOARD_SOURCES =
      [
        "src/main/kotlin/io/prometheus/common/dashboard",
        "src/main/kotlin/io/prometheus/proxy/dashboard",
        "src/main/kotlin/io/prometheus/agent/dashboard",
      ]

    // An hx-on attribute, a js: or javascript: value, but not a script's name before a colon (dashboard.js:), or an
    // hx-trigger with a [filter] on its line.
    val EVAL_FEATURES = Regex("""hx-on|(?<![\w.])js:|javascript:|hx-trigger[^\n]*\[""")

    // A CSP source for [script], by its SHA-256, computed apart from SecurityHeaders.
    fun sha256Source(script: String): String =
      "'sha256-" +
        Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(script.toByteArray())) + "'"
  }
}
