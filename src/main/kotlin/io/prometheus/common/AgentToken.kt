package io.prometheus.common

/** Reads an agent's token as a setting of the proxy's or the agent's gives it, alike on both sides. */
internal object AgentToken {
  // What a gRPC header carries as it is: printable ASCII, from ' ' to '~', a space at either end included. gRPC drops a
  // header with any other ASCII character in it, and sends each other character as '?'.
  private val HEADER_CHARS = ' '..'~'

  /**
   * [value], a token, without the line breaks at its end, which one read from a file, or written with `echo`, has. So
   * the token works whichever side's has them. Empty when nothing else is in it.
   *
   * Throws an [IllegalArgumentException] for a token with any other character a gRPC header can't carry, since no agent
   * could connect with it to a proxy that checks it. The message names [setting], and never shows the token.
   */
  fun of(
    setting: String,
    value: String,
  ): String {
    val token = value.trimEnd('\n', '\r')
    require(token.all { it in HEADER_CHARS }) {
      "$setting has a character a gRPC header can't carry, such as a tab, an accented letter, or a line break before " +
        "its end: a token is made of letters a to z, digits, punctuation, and spaces"
    }
    return token
  }
}
