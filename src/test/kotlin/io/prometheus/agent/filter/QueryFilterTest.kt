package io.prometheus.agent.filter

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

// AgentHttpServiceTest has what a target is sent over HTTP, and the ways a client can write a parameter's name.
class QueryFilterTest : StringSpec() {
  private fun sent(
    query: String,
    url: String = TARGET,
    allowed: List<String>? = null,
  ) = QueryFilter(allowed?.toSet()).sentTo(url, query)

  init {
    "with no list, every parameter but debug should reach a target whose URL sets none" {
      sent("name%5B%5D=up&prefix=x&debug=text&b=%2F+x") shouldBe "name%5B%5D=up&prefix=x&b=%2F+x"
      sent("") shouldBe ""
    }

    // Netdata's allmetrics takes the last format it's given, and answers json in a format a filter lets through whole.
    "a scrape should not override a parameter the target's URL sets" {
      [
        "format=json" to "",
        "format=json&a=1" to "a=1",
        "a=1&%66ormat=json&b=2" to "a=1&b=2",
        "Format=json&+format=json&format" to "",
        "a=1;format=json" to "a=1",
        "formats=json&a=format" to "formats=json&a=format",
      ].forEach { (query, expected) ->
        withClue(query) { sent(query, "$TARGET?format=prometheus") shouldBe expected }
      }
    }

    "the parameters a target's URL sets should be read however it writes them" {
      [
        "$TARGET?collect[]=cpu",
        "$TARGET?collect%5B%5D=cpu",
        "$TARGET?a=1&collect[]=cpu",
        "$TARGET?a=1;collect[]=cpu#part",
        "$TARGET?collect[]",
      ].forEach { url ->
        withClue(url) { sent("collect%5B%5D=meminfo&b=2", url) shouldBe "b=2" }
      }
      // None, though the URL has a ? or a fragment that looks like one
      ["$TARGET?", "$TARGET?&", "$TARGET#?b=1"].forEach { url ->
        withClue(url) { sent("collect%5B%5D=meminfo&b=2", url) shouldBe "collect%5B%5D=meminfo&b=2" }
      }
    }

    "with a list, only the parameters it names should reach the target" {
      val allowed = ["name[]", "target"]
      [
        "name%5B%5D=up&prefix=x&target=a%26b" to "name%5B%5D=up&target=a%26b",
        "name[]=up&name%5B%5D=down" to "name[]=up&name%5B%5D=down",
        "prefix=x&target=a" to "target=a",
        "target" to "target",
        // Not a name on the list as it's written there
        "Target=a&+target=a&targets=a&name=up" to "",
        "target=a;prefix=x" to "target=a",
        "%zz=1&target=a" to "target=a",
        "" to "",
      ].forEach { (query, expected) ->
        withClue(query) { sent(query, allowed = allowed) shouldBe expected }
      }
    }

    "an empty list should let no parameter through" {
      ["prefix=x", "name%5B%5D=up&a=1", "a", "=x", ""].forEach { query ->
        withClue(query) { sent(query, allowed = []) shouldBe "" }
      }
    }

    "a list should not let through debug, or a parameter the target's URL sets" {
      sent("format=json&debug=x&a=1", "$TARGET?format=prometheus", ["format", "debug", "a"]) shouldBe "a=1"
    }
  }

  private companion object {
    const val TARGET = "http://localhost/metrics"
  }
}
