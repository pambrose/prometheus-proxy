@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.every
import io.mockk.mockk
import io.prometheus.Proxy
import io.prometheus.common.AgentValues.escaped
import io.prometheus.common.BaseOptions.Companion.failOnInvalidConfig
import io.prometheus.common.ConfigLoadException
import io.prometheus.common.awaitOnDaemonThread
import io.prometheus.common.proxyOptionsFromConfig
import io.prometheus.proxy.AgentAuthManager.AuthEntry
import io.prometheus.proxy.AgentAuthManager.Companion.LEGACY_IDENTITY_NAME
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

class AgentAuthManagerTest : StringSpec() {
  private fun identity(vararg patterns: String): AgentIdentity = AgentIdentity("test", ByteArray(0), patterns.toList())

  // The refusal, in full: it names the entry and why, and holds no token value.
  private val reservedNameMessage =
    "proxy.auth identity name '$LEGACY_IDENTITY_NAME' is reserved for the legacy proxy.agentToken"

  // The regex the glob matcher replaced: `*` as `.*`, `?` as `.`, anything else literal. Correct, but it backtracks,
  // so it serves only as a reference on short inputs.
  private fun referenceRegex(glob: String): Regex =
    Regex(
      glob.map {
        when (it) {
          '*' -> ".*"
          '?' -> "."
          else -> Regex.escape(it.toString())
        }
      }.joinToString(""),
    )

  init {
    // ---- glob / isAuthorized semantics ----

    "an identity with no patterns authorizes every path" {
      val identity = identity()
      identity.isAuthorized("anything").shouldBeTrue()
      identity.isAuthorized("team_a_metrics").shouldBeTrue()
    }

    "a trailing-star pattern matches by prefix" {
      val identity = identity("team_a_*")
      identity.isAuthorized("team_a_metrics").shouldBeTrue()
      identity.isAuthorized("team_a_").shouldBeTrue()
      identity.isAuthorized("team_b_metrics").shouldBeFalse()
    }

    "an exact pattern matches only that path" {
      val identity = identity("metrics")
      identity.isAuthorized("metrics").shouldBeTrue()
      identity.isAuthorized("metrics2").shouldBeFalse()
      identity.isAuthorized("ametrics").shouldBeFalse()
    }

    "isAuthorized normalizes a leading slash before matching" {
      identity("team_a_*").isAuthorized("/team_a_metrics").shouldBeTrue()
    }

    "a question-mark matches exactly one character" {
      val identity = identity("team_?")
      identity.isAuthorized("team_a").shouldBeTrue()
      identity.isAuthorized("team_ab").shouldBeFalse()
      identity.isAuthorized("team_").shouldBeFalse()
    }

    "regex metacharacters in a pattern match literally" {
      val identity = identity("app.v1")
      identity.isAuthorized("app.v1").shouldBeTrue()
      identity.isAuthorized("appxv1").shouldBeFalse()
    }

    // A path loses one leading slash before its globs see it, but a configured glob kept its own, so "/team_a_*",
    // written as agent paths and the denial log write them, loaded without a word and refused every path. A glob loses
    // one leading slash too, as a path does.
    "a configured pattern with a leading slash matches a path with or without one" {
      val identity = AgentAuthManager.create([AuthEntry("team_a", "tok_a", ["/team_a_*"])], "").resolveToken("tok_a")

      identity.shouldNotBeNull().isAuthorized("team_a_metrics").shouldBeTrue()
      identity.isAuthorized("/team_a_metrics").shouldBeTrue()
      identity.isAuthorized("team_b_metrics").shouldBeFalse()
    }

    // A path the proxy accepts has no '/' once its leading one is gone (AgentValues.segmentProblem), so a pattern with
    // one left can't match any, as the agent's own path with one left fails its startup.
    "a configured pattern with a slash after its leading one fails startup, naming it" {
      ["//team_a_*", "team_a/*", "/team_a/metrics"].forEach { glob ->
        val message =
          shouldThrow<IllegalArgumentException> {
            AgentAuthManager.create([AuthEntry("team_a", "tok_a", ["ok_*", glob])], "")
          }.message
        message shouldBe
          "proxy.auth identity 'team_a' has path pattern '$glob', which no path can match: a path is one segment, " +
          "with no '/' or '\\' after its leading one, encoded or not"
      }
    }

    "multiple patterns authorize a path matching any of them" {
      val identity = identity("team_a_*", "shared_metrics")
      identity.isAuthorized("team_a_x").shouldBeTrue()
      identity.isAuthorized("shared_metrics").shouldBeTrue()
      identity.isAuthorized("team_b_x").shouldBeFalse()
    }

    // October #22: a glob was matched as a backtracking regex, `*` as `.*`, which tries every placement of every star
    // before it gives up: `*_*_*_*_metrics` took about 9 seconds on a 512-character path it didn't match, holding a
    // gRPC thread. The matcher is now linear in the path for a given glob. A path of 4,096 characters, past
    // maxPathLength, would take the regex far longer than the timeout. Matched on a daemon thread so the timeout can
    // fail a match that never returns.
    "a glob with several stars answers a long path it doesn't match promptly".config(timeout = 10.seconds) {
      val underscores = "_".repeat(4096)
      awaitOnDaemonThread { identity("*_*_*_*_metrics").isAuthorized(underscores) }.shouldBeFalse()
      awaitOnDaemonThread { identity("*a*a*a*a*a*b").isAuthorized("a".repeat(4096)) }.shouldBeFalse()
    }

    "a star matches an empty run, and only a whole path matches" {
      val identity = identity("a*b*c")
      identity.isAuthorized("abc").shouldBeTrue()
      identity.isAuthorized("a__b__c").shouldBeTrue()
      identity.isAuthorized("abcd").shouldBeFalse()
      identity.isAuthorized("xabc").shouldBeFalse()
      identity("*").isAuthorized("").shouldBeTrue()
      identity("**").isAuthorized("anything").shouldBeTrue()
      identity("a*").isAuthorized("").shouldBeFalse()
    }

    // A matcher that resumes from the first star instead of the last, or skips the stars a glob ends with, gets these
    // wrong.
    "a mismatch backs up to the last star, and trailing stars match nothing" {
      identity("*ab*cd").isAuthorized("aab_abccd").shouldBeTrue()
      identity("*ab*cd").isAuthorized("aab_abccde").shouldBeFalse()
      identity("ab**").isAuthorized("ab").shouldBeTrue()
      identity("a?*").isAuthorized("a").shouldBeFalse()
    }

    // Wildcards in the path are ordinary characters: only the glob's own `*` and `?` are wildcards.
    "a star or question mark in the path is matched as a literal character" {
      identity("a?c").isAuthorized("a*c").shouldBeTrue()
      identity("abc").isAuthorized("a?c").shouldBeFalse()
      identity("a*c").isAuthorized("a*c").shouldBeTrue()
    }

    // The matcher must agree with the regex it replaced on every input. Seeded, so a failure reproduces.
    "the glob matcher agrees with the reference regex on random short globs and paths" {
      val random = Random(22)
      val globChars = "ab_*?"
      val pathChars = "ab_"
      repeat(20_000) {
        val glob = String(CharArray(random.nextInt(0, 7)) { globChars[random.nextInt(globChars.length)] })
        val path = String(CharArray(random.nextInt(0, 9)) { pathChars[random.nextInt(pathChars.length)] })
        withClue("glob '$glob' against '$path'") {
          AgentAuthManager.globMatches(glob, path) shouldBe referenceRegex(glob).matches(path)
        }
      }
    }

    "a glob with several stars answers a long path it matches promptly".config(timeout = 10.seconds) {
      val underscores = "_".repeat(4096)
      awaitOnDaemonThread { identity("*_*_*_*_metrics").isAuthorized(underscores + "metrics") }.shouldBeTrue()
      awaitOnDaemonThread { identity("*a*a*a*a*a*b").isAuthorized("a".repeat(4096) + "b") }.shouldBeTrue()
    }

    // ---- token resolution ----

    "resolveToken returns the matching identity" {
      val manager =
        AgentAuthManager.create(
          authEntries =
            [
              AuthEntry("team_a", "tok_a", ["team_a_*"]),
              AuthEntry("team_b", "tok_b", ["team_b_*"]),
            ],
          legacyToken = "",
        )
      manager.resolveToken("tok_a")?.name shouldBe "team_a"
      manager.resolveToken("tok_b")?.name shouldBe "team_b"
    }

    "resolveToken returns null for an unknown token" {
      val manager = AgentAuthManager.create([AuthEntry("team_a", "tok_a", ["team_a_*"])], "")
      manager.resolveToken("nope").shouldBeNull()
    }

    "resolveToken rejects a same-length but different token" {
      val manager = AgentAuthManager.create([AuthEntry("team_a", "abcdef", ["*"])], "")
      manager.resolveToken("abcxyz").shouldBeNull()
    }

    "the legacy token resolves to an allow-all identity" {
      val manager = AgentAuthManager.create(authEntries = [], legacyToken = "legacy-secret")
      val identity = manager.resolveToken("legacy-secret")
      identity?.name shouldBe LEGACY_IDENTITY_NAME
      identity?.isAuthorized("any_path")?.shouldBeTrue()
    }

    "the legacy token coexists with per-agent identities" {
      val manager =
        AgentAuthManager.create(
          authEntries = [AuthEntry("team_a", "tok_a", ["team_a_*"])],
          legacyToken = "legacy-secret",
        )
      manager.resolveToken("tok_a")?.name shouldBe "team_a"
      manager.resolveToken("legacy-secret")?.name shouldBe LEGACY_IDENTITY_NAME
      // The per-agent identity is still constrained even though the legacy identity is allow-all.
      manager.resolveToken("tok_a")?.isAuthorized("team_b_x")?.shouldBeFalse()
    }

    // ---- isEnabled ----

    "isEnabled is false when no identities and no legacy token are configured" {
      AgentAuthManager.create([], "").isEnabled.shouldBeFalse()
    }

    "isEnabled is true when only the legacy token is configured" {
      AgentAuthManager.create([], "legacy-secret").isEnabled.shouldBeTrue()
    }

    "isEnabled is true when per-agent identities are configured" {
      AgentAuthManager.create([AuthEntry("team_a", "tok_a", [])], "").isEnabled.shouldBeTrue()
    }

    // ---- fail-fast construction ----

    "an empty identity name is rejected" {
      shouldThrow<IllegalArgumentException> {
        AgentAuthManager.create([AuthEntry("", "tok", [])], "")
      }
    }

    "an empty identity token is rejected" {
      shouldThrow<IllegalArgumentException> {
        AgentAuthManager.create([AuthEntry("team_a", "", [])], "")
      }
    }

    // A token read from a file ends in a line break, and no agent's ever does
    "an identity's token loses the line breaks at its end, before the checks" {
      val manager = AgentAuthManager.create([AuthEntry("team_a", "tok_a\r\n", ["*"])], "")
      manager.resolveToken("tok_a")?.name shouldBe "team_a"

      shouldThrow<IllegalArgumentException> { AgentAuthManager.create([AuthEntry("team_a", "\n", [])], "") }
        .message shouldBe "proxy.auth identity 'team_a' has an empty token"
      shouldThrow<IllegalArgumentException> {
        AgentAuthManager.create([AuthEntry("team_a", "tok", []), AuthEntry("team_b", "tok\n", [])], "")
      }.message.orEmpty() shouldContain "proxy.auth identities share a token"
    }

    "an identity's token no gRPC header can carry is refused, naming the identity and not the token" {
      val message =
        shouldThrow<IllegalArgumentException> { AgentAuthManager.create([AuthEntry("team_a", "tok\t7q", [])], "") }
          .message.orEmpty()
      message shouldStartWith "The token of proxy.auth identity 'team_a' has a character a gRPC header can't carry"
      message shouldNotContain "7q"
    }

    "duplicate identity names are rejected" {
      shouldThrow<IllegalArgumentException> {
        AgentAuthManager.create(
          [
            AuthEntry("team_a", "tok_a", []),
            AuthEntry("team_a", "tok_b", []),
          ],
          "",
        )
      }
    }

    "a per-agent identity named like the legacy identity is refused as reserved alongside the legacy token" {
      shouldThrow<IllegalArgumentException> {
        AgentAuthManager.create(
          [AuthEntry(LEGACY_IDENTITY_NAME, "tok", [])],
          legacyToken = "legacy-secret",
        )
      }.message shouldBe reservedNameMessage
    }

    // With no proxy.agentToken there was nothing for the name to collide with, so the entry loaded, and the dashboard
    // then showed that real identity as "shared token". The name is reserved whether or not the token is set.
    "a per-agent identity named like the legacy identity is refused without a legacy token" {
      shouldThrow<IllegalArgumentException> {
        AgentAuthManager.create([AuthEntry(LEGACY_IDENTITY_NAME, "tok", ["team_a_*"])], legacyToken = "")
      }.message shouldBe reservedNameMessage
    }

    // The dashboard's identityLabel matches the name exactly, so only the exact name is reserved.
    "a name that only resembles the legacy identity's is accepted" {
      val manager =
        AgentAuthManager.create(
          [
            AuthEntry("$LEGACY_IDENTITY_NAME-2", "tok_a", []),
            AuthEntry(LEGACY_IDENTITY_NAME.uppercase(), "tok_b", []),
          ],
          legacyToken = "legacy-secret",
        )
      manager.resolveToken("tok_a")?.name shouldBe "$LEGACY_IDENTITY_NAME-2"
      manager.resolveToken("tok_b")?.name shouldBe LEGACY_IDENTITY_NAME.uppercase()
      manager.resolveToken("legacy-secret")?.name shouldBe LEGACY_IDENTITY_NAME
    }

    // How a standalone proxy reports it: Proxy.main builds the Proxy, and with it the manager, under
    // failOnInvalidConfig, which logs one "Invalid configuration:" line and exits 1; embedded = true throws that line
    // as a ConfigLoadException instead, so the test can read it. Read from a config file through the production
    // factory, so the entry reaches the check as written.
    "the reserved name in a config file fails startup as an invalid configuration" {
      val fileOptions =
        proxyOptionsFromConfig("""proxy.auth = [{ name = "$LEGACY_IDENTITY_NAME", token = "tok", paths = [] }]""")
      val proxy =
        mockk<Proxy> {
          every { proxyConfigVals } returns fileOptions.configVals.proxy
          every { options } returns fileOptions
        }
      val message =
        shouldThrow<ConfigLoadException> { failOnInvalidConfig(embedded = true) { AgentAuthManager(proxy) } }.message
      message shouldBe "Invalid configuration: $reservedNameMessage"
    }

    "a pattern no path can match in a config file fails startup as an invalid configuration" {
      val fileOptions =
        proxyOptionsFromConfig("""proxy.auth = [{ name = "team_a", token = "tok", paths = ["//team_a_*"] }]""")
      val proxy =
        mockk<Proxy> {
          every { proxyConfigVals } returns fileOptions.configVals.proxy
          every { options } returns fileOptions
        }
      val message =
        shouldThrow<ConfigLoadException> { failOnInvalidConfig(embedded = true) { AgentAuthManager(proxy) } }.message
      message shouldBe
        "Invalid configuration: proxy.auth identity 'team_a' has path pattern '//team_a_*', which no path can match: " +
        "a path is one segment, with no '/' or '\\' after its leading one, encoded or not"
    }

    // resolveToken() takes the first digest match, so two identities sharing a token silently
    // collapse to whichever comes first — the second is dead config the operator never gets told
    // about. The refusal names the identities, never the token, since it reaches the log.
    "duplicate identity tokens are rejected, naming the identities and not the token" {
      val message =
        shouldThrow<IllegalArgumentException> {
          AgentAuthManager.create(
            [
              AuthEntry("team_a", "shared", []),
              AuthEntry("team_b", "shared", []),
            ],
            "",
          )
        }.message
      message shouldBe "proxy.auth identities share a token: team_a, team_b"
    }

    // The bite: per-agent identities are ordered ahead of the legacy identity, so reusing the legacy
    // token value for a per-agent entry silently strips the legacy allow-all scope down to that
    // entry's patterns — while the "legacy token is active as an allow-all identity" warning still
    // fires, telling the operator the opposite of what is happening.
    "a per-agent identity reusing the legacy token value is rejected, naming the identities and not the token" {
      val message =
        shouldThrow<IllegalArgumentException> {
          AgentAuthManager.create(
            [AuthEntry("team_a", "shared", ["team_a_*"])],
            legacyToken = "shared",
          )
        }.message
      message shouldBe "proxy.auth identities share a token: team_a, $LEGACY_IDENTITY_NAME"
    }

    // A blank pattern, "" or "/", matches only a blank path, and one with a character no path may hold, whitespace,
    // say, only paths the proxy refuses, so either loaded without a word and left its identity's agents refused every
    // path the rest didn't match (December 16 review, #10). Each fails startup, naming it escaped. '?' is the glob's
    // own wildcard, not a path's query, so a pattern with one still loads.
    "a blank pattern, or one with a character no path may hold, fails startup, naming it" {
      val refusals =
        mapOf(
          "" to "it's blank",
          "/" to "it's blank",
          "team a_*" to "' ' can't appear in a scrape's request path",
          "team_a#*" to "'#' can't appear in a scrape's request path",
          "team_a\r\n*" to "'\\r' can't appear in a scrape's request path",
          "team_a\u202e*" to "'\\u202e' is an invisible formatting character, which can make a path read as another",
        )
      refusals.forEach { (glob, problem) ->
        val message =
          shouldThrow<IllegalArgumentException> {
            AgentAuthManager.create([AuthEntry("team_a", "tok_a", ["ok_*", glob])], "")
          }.message
        withClue(escaped(glob)) {
          message shouldBe
            "proxy.auth identity 'team_a' has path pattern '${escaped(glob)}', which no path can match: $problem"
        }
      }

      val identity = AgentAuthManager.create([AuthEntry("team_a", "tok_a", ["team_?_*"])], "").resolveToken("tok_a")
      identity.shouldNotBeNull().isAuthorized("team_a_metrics").shouldBeTrue()
    }

    // A data class's toString() names every property, so a string naming an entry would have held its token.
    "an auth entry's string should mask its token" {
      val entry = AuthEntry("team_a", "s3cret-token", ["team_a_*"])

      entry.toString() shouldBe "AuthEntry(name=team_a, token=***, paths=[team_a_*])"
    }
  }
}
