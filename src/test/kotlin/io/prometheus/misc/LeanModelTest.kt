@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.io.File

// A Lean model in specs/lean copies the Kotlin functions it models, each in a `/- kotlin: <source> <function>`
// comment, and its proofs are of the model, so a change to a function that left its copy behind would leave them
// proving something the proxy no longer runs.
class LeanModelTest : StringSpec() {
  init {
    "every Kotlin copy in a Lean model should be the function as its source has it" {
      val copies = leanCopies()
      copies.shouldNotBeEmpty()

      copies.forEach { copy ->
        withClue(
          "${copy.model} copies ${copy.function} from ${copy.source}: bring the copy, the model, and its proof " +
            "in step with the function, then run make lean-checks",
        ) {
          functionText(File(copy.source).readLines(), copy.function) shouldBe copy.text
        }
      }
    }

    // A model whose copies were all deleted would pass the check above without being checked at all.
    "every Lean model should copy the Kotlin it models" {
      val copied = leanCopies().map { it.model }.toSet()
      val models = leanFiles().filter { it.name == "Model.lean" }.map { it.path }
      models.shouldNotBeEmpty()
      models.filter { it !in copied }.shouldBeEmpty()
    }

    // A copy whose opening line COPY doesn't read would go unchecked, with nothing said.
    "every Kotlin copy's opening line should be one the check reads" {
      leanFiles().forEach { model ->
        val text = model.readText()
        withClue("${model.path}: open each copy with `/- kotlin: <source> <function>`") {
          startsOf(OPENER, text) shouldBe startsOf(COPY, text)
        }
      }
    }

    "a function's text runs from its fun line to the brace at that line's indent, with the indent taken off" {
      val source =
        """
        |class Outer {
        |  /** Not part of it. */
        |  fun inner(
        |    a: Int,
        |  ): Int {
        |    if (a > 0) {
        |      return a
        |    }
        |
        |    return 0
        |  }
        |
        |  fun other() = 1
        |}
        """.trimMargin().lines()

      functionText(source, "inner") shouldBe
        """
        |fun inner(
        |  a: Int,
        |): Int {
        |  if (a > 0) {
        |    return a
        |  }
        |
        |  return 0
        |}
        """.trimMargin()
      functionText(source, "missing").shouldBeNull()
    }

    "an expression body runs to the last line deeper than its fun line, and every overload is copied" {
      val source =
        """
        |object Outer {
        |  fun one() = 1
        |
        |  fun kept(
        |    rest: Int,
        |    count: Int,
        |  ): Int =
        |    if (count > 0)
        |      minOf(rest, count)
        |    else
        |      rest
        |
        |  fun kept(rest: Int): Int {
        |    return rest
        |  }
        |}
        """.trimMargin().lines()

      functionText(source, "one") shouldBe "fun one() = 1"
      functionText(source, "kept") shouldBe
        """
        |fun kept(
        |  rest: Int,
        |  count: Int,
        |): Int =
        |  if (count > 0)
        |    minOf(rest, count)
        |  else
        |    rest
        |
        |fun kept(rest: Int): Int {
        |  return rest
        |}
        """.trimMargin()
    }

    "an extension function is copied by its receiver and name" {
      val source =
        """
        |object Outer {
        |  private fun String.trimmed(): String = trim()
        |
        |  private fun trimmed(): Int = 0
        |}
        """.trimMargin().lines()

      functionText(source, "String.trimmed") shouldBe "private fun String.trimmed(): String = trim()"
    }

    "a property is copied by its modifiers and name" {
      val source =
        """
        |class Outer(val limit: Int) {
        |  protected val limited = limit > 0
        |  private const val NAME = "name"
        |
        |  fun other() {
        |    val limited = false
        |  }
        |}
        """.trimMargin().lines()

      functionText(source, "protected val limited") shouldBe "protected val limited = limit > 0"
      functionText(source, "private const val NAME") shouldBe "private const val NAME = \"name\""
      functionText(source, "protected val limit").shouldBeNull()
    }
  }

  private data class KotlinCopy(
    val model: String,
    val source: String,
    val function: String,
    val text: String,
  )

  companion object {
    private const val LEAN_DIR = "specs/lean"

    // A copy's comment: its source file and function on the opening line, an extension function named with its
    // receiver, as `List<Regex>.matchesEither`, and a property with its modifiers, as `private const val COUNTER_TYPE`,
    // then the function, then `-/` on a line of its own.
    private val COPY = Regex("""/- kotlin: (\S+) ([^\n]+)\n(.*?)\n-/""", RegexOption.DOT_MATCHES_ALL)

    // Anything that looks like a copy's opening line, however it's spelled
    private val OPENER = Regex("""^[ \t]*/-+\s*kotlin\s*:""", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE))

    private fun startsOf(
      regex: Regex,
      text: String,
    ): List<Int> = regex.findAll(text).map { it.range.first }.toList()

    // The Lean files, leaving out Lake's build directory
    private fun leanFiles(): List<File> =
      File(LEAN_DIR).walkTopDown()
        .onEnter { it.name != ".lake" }
        .filter { it.extension == "lean" }
        .sortedBy { it.path }
        .toList()

    // The Kotlin copies in the Lean files
    private fun leanCopies(): List<KotlinCopy> =
      leanFiles().flatMap { model ->
        COPY.findAll(model.readText()).map { match ->
          val (source, function, text) = match.destructured
          KotlinCopy(model.path, source, function, text)
        }
      }

    // Every declaration of `fun [name](`, or of the property [name], given with its modifiers and `val`, in [lines], in
    // order and joined by a blank line, each from its first line to its end with that line's indent taken off; null
    // when there's none
    private fun functionText(
      lines: List<String>,
      name: String,
    ): String? =
      lines.indices
        .filter { if (" val " in " $name") isProperty(lines[it], name) else "fun $name(" in lines[it] }
        .map { declaration(lines, it) }
        .ifEmpty { null }
        ?.joinToString("\n\n")

    private fun isProperty(
      line: String,
      name: String,
    ): Boolean = line.trimStart().let { it.startsWith("$name ") || it.startsWith("$name:") }

    // The declaration whose fun line is [start]: a block body ends at the brace at that line's indent, and an
    // expression body at its last line before the next one that's no deeper and doesn't continue its signature
    private fun declaration(
      lines: List<String>,
      start: Int,
    ): String {
      val indent = lines[start].takeWhile { it == ' ' }
      val closing = "$indent}"

      fun leavesBody(line: String) =
        line.isNotBlank() && line.takeWhile { it == ' ' }.length <= indent.length && !line.trimStart().startsWith(")")

      val stop =
        (start + 1 until lines.size).firstOrNull { lines[it] == closing || leavesBody(lines[it]) } ?: lines.size
      val end = if (lines.getOrNull(stop) == closing) stop else (start until stop).last { lines[it].isNotBlank() }
      return lines.subList(start, end + 1).joinToString("\n") { it.removePrefix(indent) }
    }
  }
}
