package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.grpc.Context
import io.prometheus.Proxy
import io.prometheus.common.AgentToken
import io.prometheus.common.AgentValues.pathProblem
import io.prometheus.common.AgentValues.escaped
import io.prometheus.common.Utils.sha256
import java.security.MessageDigest

/**
 * A single authenticated agent identity: a token plus the set of paths it may register.
 *
 * Not a `data class`: the [tokenDigest] is a [ByteArray], whose value-based `equals`/`hashCode`
 * a `data class` would get wrong. Identities are compared by token digest via [MessageDigest.isEqual],
 * never by object equality.
 *
 * @param name identity name: what path ownership, the binding of calls with the transport filter disabled, and
 *   `proxy.internal.maxAgentsPerIdentity` compare, and what the logs, failure messages, and dashboard show
 * @param tokenDigest SHA-256 digest of the identity's pre-shared token
 * @param pathGlobs glob patterns, matched by [AgentAuthManager.globMatches]; an empty list authorizes every path
 * @see AgentAuthManager
 */
internal class AgentIdentity(
  val name: String,
  val tokenDigest: ByteArray,
  private val pathGlobs: List<String>,
) {
  /** Returns true when this identity may register [path]. An identity with no patterns allows all paths. */
  fun isAuthorized(path: String): Boolean {
    val key = path.removePrefix("/")
    return pathGlobs.isEmpty() || pathGlobs.any { AgentAuthManager.globMatches(it, key) }
  }
}

/**
 * Resolves agent tokens to [AgentIdentity] instances and drives per-agent path authorization.
 *
 * Built from the proxy's `proxy.auth` identity list plus the legacy scalar `proxy.agentToken`
 * (honored as an allow-all identity for migration). When it holds at least one identity,
 * [ProxyGrpcService] installs [AgentAuthServerInterceptor]; otherwise the agent port stays open,
 * preserving the historical behavior when no token is configured.
 *
 * @see AgentAuthServerInterceptor
 * @see io.prometheus.proxy.ProxyServiceImpl.registerPath
 */
internal class AgentAuthManager private constructor(
  private val identities: List<AgentIdentity>,
) {
  /** True when at least one identity is configured; drives interceptor installation. */
  val isEnabled: Boolean get() = identities.isNotEmpty()

  /** How many identities agents may connect as, the legacy token's included; 0 with agent auth off. */
  val identityCount: Int get() = identities.size

  /**
   * Returns the identity whose token digest matches [presentedToken], or null if none does.
   *
   * The presented token is hashed to a fixed-length digest once and compared with
   * [MessageDigest.isEqual], so neither a token's length nor its content leaks via timing.
   */
  fun resolveToken(presentedToken: String): AgentIdentity? {
    val presentedDigest = sha256(presentedToken)
    return identities.firstOrNull { MessageDigest.isEqual(presentedDigest, it.tokenDigest) }
  }

  /**
   * A raw `proxy.auth` entry, decoupled from the generated `ConfigVals` type so [create] is unit-testable. Its
   * `toString()` masks the token, so a string that names an entry can't log it.
   */
  internal data class AuthEntry(
    val name: String,
    val token: String,
    val paths: List<String>,
  ) {
    override fun toString() = "AuthEntry(name=$name, token=***, paths=$paths)"
  }

  companion object {
    private val logger = logger {}

    /**
     * Synthetic identity name for the legacy shared `proxy.agentToken` when it is honored as allow-all. Reserved:
     * [create] refuses a `proxy.auth` entry with this name.
     */
    internal const val LEGACY_IDENTITY_NAME = "legacy-agent-token"

    /** gRPC context key carrying the resolved identity from the interceptor to the RPC handler. */
    internal val AGENT_IDENTITY_KEY: Context.Key<AgentIdentity> = Context.key("agent-identity")

    /** Production factory: reads the identity list and legacy token off the [proxy]'s config/options. */
    operator fun invoke(proxy: Proxy): AgentAuthManager =
      create(
        authEntries = proxy.proxyConfigVals.auth.map { AuthEntry(it.name, it.token, it.paths) },
        legacyToken = proxy.options.agentToken,
      )

    /**
     * Builds the manager from raw entries, validating up front (fail-fast at startup).
     *
     * Rejects empty names/tokens, an entry named [LEGACY_IDENTITY_NAME], duplicate identity names, identities that
     * share a token, and path patterns no path can match. Each entry's token is read with [AgentToken], so the checks
     * see it without the line breaks at its end, as [ProxyOptions.agentToken], the [legacyToken], already is. Each
     * pattern loses one leading slash, as a path does. A non-empty [legacyToken] is appended as an allow-all identity
     * named [LEGACY_IDENTITY_NAME].
     */
    internal fun create(
      authEntries: List<AuthEntry>,
      legacyToken: String,
    ): AgentAuthManager {
      val configured =
        authEntries.map { entry ->
          require(entry.name.isNotEmpty()) { "proxy.auth entry has an empty name" }
          // The dashboard shows this name as "shared token" (identityLabel), and the logs name the legacy token by it,
          // so a real identity with it would pass for the shared token in both. Refused with no proxy.agentToken set
          // too: the dashboard would mislabel it all the same, and setting the token later would fail on a duplicate.
          require(entry.name != LEGACY_IDENTITY_NAME) {
            "proxy.auth identity name '${entry.name}' is reserved for the legacy proxy.agentToken"
          }
          val token = AgentToken.of("The token of proxy.auth identity '${entry.name}'", entry.token)
          require(token.isNotEmpty()) { "proxy.auth identity '${entry.name}' has an empty token" }
          AgentIdentity(entry.name, sha256(token), pathGlobs(entry))
        }

      val legacyIdentity =
        if (legacyToken.isEmpty()) {
          null
        } else {
          if (configured.isNotEmpty())
            logger.warn {
              "Legacy proxy.agentToken is active as an allow-all identity alongside " +
                "${configured.size} per-agent ${if (configured.size == 1) "identity" else "identities"}"
            }
          AgentIdentity(LEGACY_IDENTITY_NAME, sha256(legacyToken), [])
        }

      val allIdentities = configured + listOfNotNull(legacyIdentity)

      val duplicateNames = allIdentities.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys
      require(duplicateNames.isEmpty()) { "Duplicate proxy.auth identity names: ${duplicateNames.joinToString()}" }

      // resolveToken() takes the first digest match, so a shared token makes every later identity
      // dead config. Named identities are ordered ahead of the legacy one, so reusing the legacy
      // token value would also silently narrow its allow-all scope. Compare digests, not tokens, and
      // report only names so no token value reaches the logs.
      val duplicateTokenNames =
        allIdentities
          .groupBy { it.tokenDigest.toList() }
          .values
          .filter { it.size > 1 }
          .flatMap { group -> group.map { it.name } }
      require(duplicateTokenNames.isEmpty()) {
        "proxy.auth identities share a token: ${duplicateTokenNames.joinToString()}"
      }

      if (allIdentities.isNotEmpty())
        logger.info { "Per-agent auth enabled with identities: ${allIdentities.joinToString { it.name }}" }

      return AgentAuthManager(allIdentities)
    }

    // [entry]'s path patterns, each without one leading slash, as a path loses one before its patterns see it: a
    // pattern written as agent paths are, "/team_a_*", loaded without a word and matched no path, so it refused every
    // path the identity registered. A pattern that can't match any path whose characters and form the proxy accepts
    // fails startup, as an agent's configured path the proxy would refuse does: a blank one, "" or "/", which only a
    // blank path matches, and the proxy refuses those; and one whose characters or form the proxy refuses in every path
    // it could match (AgentValues.pathProblem), a slash left in it, whitespace, or '#', say, but for '?', the glob's
    // own wildcard. Either kind left the identity's agents refused every path the rest didn't match, with no word at
    // startup of why (December 16 review, #10). A pattern that matches only paths past maxPathLength, or the proxy's
    // own, still loads. specs/lean proves the check refuses exactly the patterns no path of an accepted form matches.
    private fun pathGlobs(entry: AuthEntry): List<String> =
      entry.paths.map { glob ->
        val key = glob.removePrefix("/")
        val problem = if (key.isEmpty()) "it's blank" else pathProblem(key.replace('?', 'x'))
        require(problem == null) {
          "proxy.auth identity '${entry.name}' has path pattern '${escaped(glob)}', which no path can match: $problem"
        }
        key
      }

    /**
     * Returns whether the single-segment [glob] matches all of [text], case-sensitively: `*` matches any run of
     * characters, `?` matches one, and every other character matches itself. Paths are single-segment because
     * [ProxyPathManager] rejects multi-segment registrations.
     *
     * Two pointers, not a regex. On a mismatch the glob backs up to just after its last `*`, which takes one more
     * character of the text, and nothing before that star is revisited: the star can absorb whatever an earlier one
     * did. So its loop runs at most (the text's length + 1) × (the glob's length + 1) times. `specs/lean` proves that
     * bound, and that the matcher follows the rules above for every glob and text. The regex this replaced (`*` as
     * `.*`) backtracked through every placement of every star, so `*_*_*_*_metrics` took about 9 seconds on a
     * 512-character path it didn't match (October #22).
     */
    internal fun globMatches(
      glob: String,
      text: String,
    ): Boolean {
      var g = 0
      var t = 0
      // The glob index of the last `*` passed, or -1, and the text index that star's run currently ends at.
      var star = -1
      var starEnd = 0
      while (t < text.length) {
        when {
          g < glob.length && glob[g] == '*' -> {
            star = g++
            starEnd = t
          }

          g < glob.length && (glob[g] == '?' || glob[g] == text[t]) -> {
            g++
            t++
          }

          star >= 0 -> {
            g = star + 1
            t = ++starEnd
          }

          else -> {
            return false
          }
        }
      }
      // The text is used up: only stars, which match nothing, may remain of the glob.
      while (g < glob.length && glob[g] == '*') {
        g++
      }
      return g == glob.length
    }
  }
}
