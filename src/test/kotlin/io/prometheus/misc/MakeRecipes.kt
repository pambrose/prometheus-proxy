package io.prometheus.misc

// The recipes of the repository's Makefile's targets, for the specs that check what a target runs.
internal object MakeRecipes {
  // A make target's recipe in [makefile]: its tab-indented lines.
  fun recipe(
    makefile: String,
    target: String,
  ) = requireNotNull(Regex("""(?m)^${Regex.escape(target)}:[^\n]*\n((?:\t[^\n]*\n)+)""").find(makefile)) {
    "no $target target in the Makefile"
  }.groupValues[1]
}
