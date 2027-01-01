@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent.discovery

import io.prometheus.agent.AgentActivityLog
import io.prometheus.agent.AgentActivityKind
import ch.qos.logback.classic.Level
import com.typesafe.config.ConfigException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.common.captureLogs
import java.io.File
import java.io.IOException

class FileDiscoverySourceTest : StringSpec() {
  private fun writeTemp(content: String): String {
    val file = File.createTempFile("discovery", ".conf")
    file.deleteOnExit()
    file.writeText(content)
    return file.absolutePath
  }

  init {
    // Reported once per change, as the log's WARN is, so a file re-read every interval is one line in the feed.
    "skipped entries should be recorded in the activity feed when the set of them changes" {
      val log = AgentActivityLog(capacity = 20)
      val path = writeTemp("""paths = [{ path = "no_url", url = "" }, { path = "", url = "http://no.path" }]""")
      val source = FileDiscoverySource(path, log)
      repeat(2) { source.read() }

      log.snapshot().entries.single().apply {
        kind shouldBe AgentActivityKind.DISCOVERY_SKIPPED
        count shouldBe 1
        detail shouldContain "2 entries need a single-segment path and a url"
      }
    }

    // November 26 #11: registered, "//metrics" was taken as "metrics" under a key the agent never looked it up by.
    "an entry whose path has more than one segment should be skipped" {
      val entries = """{ path = "//metrics", url = "http://a/m" }, { path = "ok_metrics", url = "http://b/m" }"""
      val path = writeTemp("paths = [$entries]")
      val source = FileDiscoverySource(path)

      source.read().map { it.path } shouldBe ["ok_metrics"]
      source.skippedEntries.map { it.path } shouldBe ["//metrics"]
    }

    "parses a valid HOCON discovery file (labels/name defaulted)" {
      val path = writeTemp(
        """
        paths = [
          { name = "a", path = "a_metrics", url = "http://a/m", labels = "{}" }
          { path = "b_metrics", url = "http://b/m" }
        ]
        """.trimIndent(),
      )

      val result = FileDiscoverySource(path).read()

      result.size shouldBe 2
      result[0] shouldBe DiscoveredPath("a", "a_metrics", "http://a/m", "{}")
      result[1].name shouldBe "b_metrics" // name defaults to path
      result[1].labels shouldBe "{}" // labels defaults to "{}"
    }

    "parses a valid JSON discovery file" {
      val path = writeTemp("""{ "paths": [ { "path": "a_metrics", "url": "http://a/m" } ] }""")

      val result = FileDiscoverySource(path).read()

      result.size shouldBe 1
      result[0].path shouldBe "a_metrics"
    }

    // A null list is what Go's encoding/json writes for an empty slice that was never filled.
    "a valid-but-empty paths list returns an empty list" {
      for (content in ["paths = []", """{"paths": []}""", """{"paths": null}"""]) {
        withClue(content) { FileDiscoverySource(writeTemp(content)).read().shouldBeEmpty() }
      }
    }

    // Taken for a file that lists no paths, each of these had the agent drop every one it had discovered.
    "a file with no paths key, as one being written again or with the key mistyped, should fail the read" {
      val contents =
        mapOf(
          "emptied" to "",
          "a blank line" to "\n",
          "comments alone" to "// The targets go here\n",
          "an empty object" to "{}",
          "cut off before the list" to "host = app.internal\n",
          "a mistyped key" to """path = [ { path = "a_metrics", url = "http://a/m" } ]""",
        )
      contents.forEach { (case, content) ->
        withClue(case) {
          shouldThrow<IOException> { FileDiscoverySource(writeTemp(content)).read() }
            .message shouldContain "has no paths key"
        }
      }
    }

    // The parser and the resolver recurse, and the StackOverflowError stopped the agent, as an Error does. Deep enough
    // for any thread's stack.
    "a file nested too deeply for the parser or the resolver should fail the read" {
      val contents =
        mapOf(
          "lists" to "paths = ${"[".repeat(DEPTH)}${"]".repeat(DEPTH)}",
          "objects" to "a = ${"{ a = ".repeat(DEPTH)}1${" }".repeat(DEPTH)}\npaths = []",
          "substitutions" to (1..DEPTH).joinToString("\n") { $$"a$$it = ${a$${it + 1}}" } + "\na${DEPTH + 1} = 1",
        )
      contents.forEach { (case, content) ->
        withClue(case) {
          shouldThrow<IOException> { FileDiscoverySource(writeTemp(content)).read() }
            .message shouldContain "is nested too deeply"
        }
      }
    }

    "a missing file throws (not treated as empty)" {
      shouldThrow<ConfigException> { FileDiscoverySource("/nonexistent/discovery-file.conf").read() }
    }

    "a malformed file throws" {
      shouldThrow<ConfigException> { FileDiscoverySource(writeTemp("paths = [ { path = ")).read() }
    }

    "an element missing a required field throws" {
      shouldThrow<ConfigException> { FileDiscoverySource(writeTemp("""paths = [ { name = "a" } ]""")).read() }
    }

    // A blank path or url parses, but could never register: AgentPathManager requires both. Left in the desired set it
    // threw on every reconcile, logging a stack trace each time, so it is dropped where the file is read.
    "an entry with a blank path or url is skipped, and the rest of the file still reads" {
      val path =
        writeTemp(
          """
          paths = [
            { path = "", url = "http://app1.local/metrics" }
            { path = "app2_metrics", url = "" }
            { path = "app3_metrics", url = "   " }
            { path = "good_metrics", url = "http://good.local/metrics" }
          ]
          """.trimIndent(),
        )

      FileDiscoverySource(path).read().map { it.path } shouldBe ["good_metrics"]
    }

    "a file that keeps the same bad entries should be reported once, not on every read" {
      val path =
        writeTemp(
          """
          paths = [
            { path = "", url = "http://app1.local/metrics" }
            { path = "good_metrics", url = "http://good.local/metrics" }
          ]
          """.trimIndent(),
        )
      val source = FileDiscoverySource(path)

      val events = captureLogs<FileDiscoverySource> { repeat(3) { source.read() } }

      events.count { it.level == Level.WARN } shouldBe 1
    }

    "a change to which entries are bad should be reported again" {
      val file = File(writeTemp("""paths = [ { path = "", url = "http://app1.local/metrics" } ]"""))
      val source = FileDiscoverySource(file.absolutePath)

      val events =
        captureLogs<FileDiscoverySource> {
          source.read()
          file.writeText("""paths = [ { path = "app2_metrics", url = "" } ]""")
          source.read()
        }

      events.count { it.level == Level.WARN } shouldBe 2
    }

    // A credential in an entry's url must not reach the log, the way every other url the agent logs is redacted.
    "a skipped entry's url is redacted" {
      val path = writeTemp("""paths = [ { path = "", url = "http://user:hunter2@app1.local/metrics?token=s3cr3t" } ]""")

      val events = captureLogs<FileDiscoverySource> { FileDiscoverySource(path).read() }

      val message = events.single { it.level == Level.WARN }.formattedMessage
      message shouldContain "http://***@app1.local/metrics?token=***"
      message shouldNotContain "hunter2"
      message shouldNotContain "s3cr3t"
    }

    // December 16 #28: the file's writer chose each value, and a path holding a line break, skipped for it, was logged
    // raw, so it forged lines in the agent's log. The log line shows each value escaped, as the feed's copy does.
    "a skipped entry's path and url should be logged escaped" {
      val entry = """{ path = "metrics\n2026-12-16 INFO forged", url = "http://app1.local/m\r\nx" }"""
      val path = writeTemp("paths = [ $entry ]")
      val log = AgentActivityLog(capacity = 20)

      val events = captureLogs<FileDiscoverySource> { FileDiscoverySource(path, log).read() }

      val message = events.single { it.level == Level.WARN }.formattedMessage
      message shouldContain """path='metrics\n2026-12-16 INFO forged'"""
      message shouldNotContain "\n"
      message shouldNotContain "\r"
      log.snapshot().entries.single().detail shouldContain """path='metrics\n2026-12-16 INFO forged'"""
    }

    // Silence after a warning is indistinguishable from the warning having stopped for some other reason.
    "fixing every bad entry should be reported once" {
      val file = File(writeTemp("""paths = [ { path = "", url = "http://app1.local/metrics" } ]"""))
      val source = FileDiscoverySource(file.absolutePath)

      val events =
        captureLogs<FileDiscoverySource> {
          source.read()
          file.writeText("""paths = [ { path = "good_metrics", url = "http://good.local/metrics" } ]""")
          repeat(3) { source.read() }
        }

      events.count { it.level == Level.INFO } shouldBe 1
    }

    // Skipped entries lived only in one log line, so an operator who missed it had no way to see them.
    "skippedEntries should report what the last read dropped" {
      val file = File(writeTemp("""paths = [ { path = "", url = "http://app1.local/metrics" } ]"""))
      val source = FileDiscoverySource(file.absolutePath)

      source.skippedEntries.shouldBeEmpty()
      source.read()
      source.skippedEntries.map { it.url } shouldBe ["http://app1.local/metrics"]

      file.writeText("""paths = [ { path = "good_metrics", url = "http://good.local/metrics" } ]""")
      source.read()
      source.skippedEntries.shouldBeEmpty()
    }

    "an empty file path is rejected" {
      shouldThrow<IllegalArgumentException> { FileDiscoverySource("").read() }
    }

    // parseFile() returns an unresolved Config, so without an explicit resolve() any HOCON
    // substitution throws ConfigException.NotResolved on the first getString(). PathDiscoveryService
    // swallows that into a per-tick warning, so discovery would be silently dead for anyone using
    // the substitution syntax that BaseOptions already supports for the main agent/proxy configs.
    "resolves HOCON substitutions against the file's own keys" {
      val path = writeTemp(
        $$"""
        host = "app.internal"
        paths = [ { path = "a_metrics", url = "http://"${host}":9090/metrics" } ]
        """.trimIndent(),
      )

      val result = FileDiscoverySource(path).read()

      result.size shouldBe 1
      result[0].url shouldBe "http://app.internal:9090/metrics"
    }

    "resolves optional substitutions that fall back to a literal" {
      val path = writeTemp(
        $$"""
        port = 9090
        port = ${?DISCOVERY_TEST_PORT_UNSET}
        paths = [ { path = "a_metrics", url = "http://a:"${port}"/metrics" } ]
        """.trimIndent(),
      )

      val result = FileDiscoverySource(path).read()

      result[0].url shouldBe "http://a:9090/metrics"
    }

    // The file's writer needs only to write it (December 4 audit, #16): an include of the agent's own config would
    // hand it the token, and a URL's would have the agent fetch it. Each kind is refused before Typesafe Config reads
    // what it names, so the included file here, which parses, never does, and the message never names it.
    "an include of any kind should fail the read without naming what it includes" {
      val included = File(writeTemp("""paths = [ { path = "secret_metrics", url = "http://secret/metrics" } ]"""))
      val includes =
        mapOf(
          """include "${included.name}"""" to "an include;",
          """include file("${included.path}")""" to "an include of a file",
          """include required(file("${included.path}"))""" to "an include of a file",
          """include url("${included.toURI().toURL()}")""" to "an include of a URL",
          """include classpath("reference.conf")""" to "an include of a classpath resource",
        )

      includes.forEach { (include, kind) ->
        // writeTemp puts it beside the included file, so the unqualified include would find it.
        val path = writeTemp("$include\npaths = []\n")

        val e = shouldThrow<ConfigException> { FileDiscoverySource(path).read() }

        e.message.orEmpty() shouldContain "A discovery file can't hold $kind"
        e.message.orEmpty() shouldNotContain included.name
      }
    }

    // With the environment, ${AGENT_TOKEN} in a url's path sent the agent's token to a host the writer chose.
    "a substitution should never resolve to an environment variable" {
      System.getenv("PATH").shouldNotBeNull()
      val required = writeTemp($$"""paths = [ { path = "a_metrics", url = "http://a/"${PATH} } ]""")
      val optional =
        writeTemp(
          $$"""
          url = "http://a:9090/metrics"
          url = ${?PATH}
          paths = [ { path = "a_metrics", url = ${url} } ]
          """.trimIndent(),
        )

      shouldThrow<ConfigException.UnresolvedSubstitution> { FileDiscoverySource(required).read() }
      FileDiscoverySource(optional).read().single().url shouldBe "http://a:9090/metrics"
    }
  }

  companion object {
    private const val DEPTH = 100_000
  }
}
