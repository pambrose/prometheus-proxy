package io.prometheus.common

import io.ktor.http.Url

/**
 * Finds the login a URL about to be shown begins with, for [Utils.sanitizeUrl] to mask, with or without a scheme, and
 * with however many slashes after one.
 *
 * A `/`, `?`, `#`, or `\` that a login should have percent-encoded ends the URL's authority, its user info, host, and
 * port, early, in the middle of the login. So where a host should stand and none can, as in `http://user:pa/ss@host`,
 * everything up to the URL's last `@` is the login. Where what stands there could be a host, as in
 * `http://user:80/ss@host` or `http://to/ken@host`, the URL reads as one with an `@` in its path, and has no login.
 */
internal object UrlLogin {
  /** What a failed fetch says when the client didn't read all of the login in its URL, or couldn't read the URL. */
  const val UNREADABLE =
    "The target's URL can't be read as it's written. It has to start with http:// or https://, with the user name " +
      "and password in it percent-encoded"

  private const val SCHEME_END = "://"

  // What ends a URL's authority, as Ktor's URL parser reads it.
  private const val AUTHORITY_END = "/?#\\"

  // What comes before a URL's authority: an http or https scheme, with however many slashes, or with the slashes and no
  // colon; another scheme and "//"; the "//" of a URL without a scheme; or nothing, for one that starts with its
  // authority. Ktor scrapes http:///host and //host as http://host. It takes the rest for a path on this machine, but a
  // slip can leave a login in any of them. A path or a query alone, "/metrics" or "?x=1", has no authority, nor does
  // "file:///etc/agent.conf".
  private val AUTHORITY_START =
    Regex(
      """^\s*+(?:https?(?::/*|//+)|[a-z][a-z0-9+.-]*://(?!/)|//+|(?![/?#]|[a-z][a-z0-9+.-]*:///))""",
      RegexOption.IGNORE_CASE,
    )

  // A host, a name or a bracketed IPv6 address, and a port, if any. A name is letters, digits, '-', '.', and '_' alone,
  // letters past ASCII included.
  private val HOST_AND_PORT = Regex("""(?:\[[\w.:%-]*]|[\p{L}\p{N}\p{M}._-]+)(?::(\d{0,5}))?""")
  private const val MAX_PORT = 65_535

  /**
   * Where the login [url] begins with is, up to the "@" that ends it, or null when it has none. That's the last "@" of
   * its authority, where a host follows it, or the authority is a host alone, and otherwise the URL's last. When that
   * one is in the value of a query parameter, what follows it may be the value's rest, so the login is all of the URL.
   */
  fun find(url: String): IntRange? {
    if ('@' !in url) return null
    val start = AUTHORITY_START.find(url)?.run { range.last + 1 } ?: return null
    val authority = url.substring(start).takeWhile { it !in AUTHORITY_END }
    val at = authority.lastIndexOf('@')
    val end =
      when {
        couldBeHost(authority.substring(at + 1)) -> if (at < 0) -1 else start + at
        isInQueryValue(url, url.lastIndexOf('@')) -> url.length
        else -> url.lastIndexOf('@')
      }
    return if (end <= start) null else start..<end
  }

  /**
   * Everything from after [text]'s first "://" to its last "@", or null when it doesn't have both, in that order: where
   * a login can be when a space may end the URL early too, which [find] doesn't look for. It can take in more than one.
   */
  fun widest(text: String): IntRange? {
    val start = text.indexOf(SCHEME_END)
    val end = text.lastIndexOf('@')
    return if (start in 0..<end) start + SCHEME_END.length..<end else null
  }

  /**
   * [message], why a fetch of [url] failed, without the login in [url]. A login the client read isn't in its messages,
   * as it's given the URL without one. Where it read only part of the login, or none, or couldn't read the URL, any of
   * the rest can be anywhere in the message, as the host it looked for, say, so [UNREADABLE] is given instead.
   */
  fun withoutLogin(
    message: String,
    url: String,
  ): String {
    val login = find(url)?.let(url::substring) ?: return message
    return if (login.none { it in AUTHORITY_END } && readsLogin(url)) message else UNREADABLE
  }

  // Whether the client reads a login in [url]; it can't where it's unable to read the URL, or to decode the login
  private fun readsLogin(url: String): Boolean =
    runCatchingNonFatal { Url(url).run { user != null || password != null } }.getOrDefault(false)

  /** Whether the "@" at [at] stands in the value of a parameter of [url]'s query, which its first "?" begins. */
  fun isInQueryValue(
    url: String,
    at: Int,
  ): Boolean {
    val query = url.substring(0, at.coerceAtLeast(0)).substringAfter('?', "")
    return '#' !in query && '=' in query.substringAfterLast('&')
  }

  // Whether [text], what stands where a URL's host does, could be one, with a port or without.
  private fun couldBeHost(text: String): Boolean {
    val match = HOST_AND_PORT.matchEntire(text) ?: return false
    return (match.groupValues[1].toIntOrNull() ?: 0) <= MAX_PORT
  }
}
