@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import ch.qos.logback.classic.Level
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeSingleton
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory

// The includes of a config file or URL: each is read as Typesafe Config reads it, a plain one that is left out is
// logged, at WARN when it's there and at INFO when it isn't, and a required one that fails ends the load. A config
// named without its directory takes a process running there, so BaseOptionsTest has those.
class LoggingIncluderTest : StringSpec() {
  init {
    // ==================== Includes that are read ====================

    "a plain include is read, and nothing is logged of it" {
      inDirectory("agent.conf" to """include "name.conf"""", "name.conf" to named("included")) {
        load() shouldBe Loaded("included")
      }
    }

    "an include in an included file is read, whichever way each is named" {
      inDirectory(
        "agent.conf" to """include file("DIR/mid.conf")""",
        "mid.conf" to """include "sub/name.conf"""",
        "sub/name.conf" to """include "../last.conf"""",
        "last.conf" to named("included"),
      ) {
        load() shouldBe Loaded("included")
      }
    }

    "a name with no extension reads each file it names, the .conf one's settings first" {
      inDirectory(
        "agent.conf" to """include "part"""",
        "part.conf" to named("conf"),
        "part.json" to """{ "agent": { "name": "json", "consolidated": true } }""",
      ) {
        val options = agentOptions(["--config", path("agent.conf")], exitOnMissingConfig = false)
        options.configVals.agent.name shouldBe "conf"
        options.configVals.agent.consolidated shouldBe true
      }
    }

    // Neither is HOCON: a properties file's values can't be read as it, and it takes a .json file that JSON refuses
    "a name with no extension reads its .json file as JSON, and its .properties one as properties" {
      inDirectory(
        "agent.conf" to """include "part"""",
        "part.properties" to "! The agent's name\nagent.name = a:b, [c",
        "json.conf" to """include file("DIR/data")""",
        "data.json" to "agent.name = included",
      ) {
        load() shouldBe Loaded("a:b, [c")
        failure("json.conf") shouldContain "data.json"
      }
    }

    // Typesafe reads the resource, which sets a whole agent, so its error is what shows it was read
    "a classpath(...) include is read, and one that isn't there is logged at INFO, with an extension or without" {
      ["no-such-resource.conf" to "settings-schema.conf", "no-such-resource" to "settings-schema"]
        .forEach { (missing, schema) ->
          inDirectory(
            "agent.conf" to """include classpath("$missing"), ${named("own")}""",
            "schema.conf" to """include classpath("io/prometheus/common/$schema")""",
          ) {
            load() shouldBe Loaded("own", """INFO The config's include "$missing" isn't there, so it's skipped""")
            failure("schema.conf") shouldContain "settings-schema.conf"
          }
        }
    }

    // ==================== Plain includes that read nothing ====================

    "a plain include whose file isn't there is logged at INFO, and the config loads without it" {
      inDirectory("agent.conf" to withInclude("gone.conf")) {
        load() shouldBe Loaded("own", """INFO The config's include "gone.conf" isn't there, so it's skipped""")
      }
    }

    "a plain include whose file can't be read is logged at WARN, which says why" {
      inDirectory("agent.conf" to withInclude("secret.conf"), "secret.conf" to named("included")) {
        withoutAccess("secret.conf") {
          load() shouldBe Loaded("own", unread("secret.conf", "secret.conf", "Permission denied"))
        }
      }
    }

    // A directory, as Docker makes in place of a bind mount's missing file
    "a plain include that names a directory is logged at WARN" {
      inDirectory("agent.conf" to withInclude("secret.conf"), "secret.conf/other.conf" to "") {
        load() shouldBe Loaded("own", unread("secret.conf", "secret.conf", "Is a directory"))
      }
    }

    // Typesafe takes a file it can't look up for a missing one, so its failure doesn't name the file
    "a plain include in a directory that can't be searched is logged at WARN, not as missing" {
      inDirectory("agent.conf" to withInclude("secrets/auth.conf"), "secrets/auth.conf" to named("included")) {
        withoutAccess("secrets") {
          load() shouldBe Loaded("own", unread("secrets/auth.conf", "secrets/auth.conf", "Permission denied"))
        }
      }
    }

    "a name with no extension whose .json file can't be read is logged at WARN, and its .conf file is read" {
      inDirectory(
        "agent.conf" to """include "part"""",
        "part.conf" to named("conf"),
        "part.json" to """{ "agent": { "name": "json" } }""",
      ) {
        withoutAccess("part.json") {
          load() shouldBe Loaded("conf", unread("part", "part.json", "Permission denied"))
        }
      }
    }

    // A mounted secret has no extension, and Typesafe reads the name for part.conf, part.json, and part.properties
    "a name that is a file with no extension is logged at WARN, which says what it needs" {
      inDirectory("agent.conf" to withInclude("secret"), "secret" to named("included")) {
        load() shouldBe
          Loaded(
            "own",
            """WARN The config's include "secret" is left out: a file it names needs a .conf, .json, or """ +
              ".properties extension",
          )
      }
    }

    "a file(...) include that can't be read is logged at WARN" {
      inDirectory(
        "agent.conf" to """include file("DIR/secret.conf"), ${named("own")}""",
        "secret.conf" to named("included"),
      ) {
        withoutAccess("secret.conf") {
          load() shouldBe Loaded("own", unread(path("secret.conf"), "secret.conf", "Permission denied"))
        }
      }
    }

    // Typesafe reads such a URL's file as it does a named one
    "an included file: URL is read, and logged as its file is when it can't be read or isn't there" {
      inDirectory(
        "agent.conf" to
          """${named("own")}, include "file://DIR/my%20secret.conf", include url("file:DIR/secret.conf")""",
        "gone.conf" to """${named("own")}, include "file://DIR/no-such.conf"""",
        "my secret.conf" to named("included"),
        "secret.conf" to "",
      ) {
        load() shouldBe Loaded("included")
        load("gone.conf") shouldBe
          Loaded("own", """INFO The config's include "file://${path("no-such.conf")}" isn't there, so it's skipped""")
        withoutAccess("my secret.conf") {
          withoutAccess("secret.conf") {
            load() shouldBe
              Loaded(
                "own",
                unread("file://${path("my%20secret.conf")}", "my secret.conf", "Permission denied"),
                unread("file:${path("secret.conf")}", "secret.conf", "Permission denied"),
              )
          }
        }
      }
    }

    // ==================== Required includes ====================

    "a required include that isn't there, or can't be read, still fails the load, wherever it is" {
      inDirectory(
        "agent.conf" to """include required("secret.conf")""",
        "outer.conf" to """include "mid.conf"""",
        "mid.conf" to """include "agent.conf"""",
        "gone.conf" to """include required("no-such.conf")""",
        "outerGone.conf" to """include "gone.conf"""",
        "secret.conf" to named("included"),
      ) {
        load("outer.conf") shouldBe Loaded("included")
        failure("gone.conf") shouldContain "no-such.conf"
        failure("outerGone.conf") shouldContain "no-such.conf"
        withoutAccess("secret.conf") {
          failure("agent.conf") shouldContain "secret.conf (Permission denied)"
          failure("outer.conf") shouldContain "secret.conf (Permission denied)"
        }
      }
    }

    // Typesafe leaves out the whole of a file named without its extension when an include it requires fails
    "a file named without its extension is left out for a required include that fails, which is logged at WARN" {
      inDirectory(
        "agent.conf" to withInclude("part"),
        "part.conf" to """include required("no-such.conf"), ${named("included")}""",
      ) {
        val loaded = load()
        loaded.name shouldBe "own"
        loaded.lines.shouldBeSingleton {
          it shouldContain """WARN The config's include "part" can't be read, so its settings are left out: """
          it shouldContain "no-such.conf"
        }
      }
    }

    "an included file with an error in it still fails the load" {
      inDirectory("agent.conf" to withInclude("broken.conf"), "broken.conf" to "agent { name = ") {
        failure("agent.conf") shouldContain "broken.conf"
      }
    }

    // ==================== Config URLs, and included ones ====================

    "a config URL's plain include is read from beside it, and one that isn't there is logged at INFO" {
      serving({
        get("/agent.conf") {
          call.respondText("""include "name.conf", include "gone.conf"""")
        }
        get("/name.conf") { call.respondText(named("included")) }
      }) { port ->
        loadFrom("http://ops:$SECRET@$LOOPBACK_HOST:$port/agent.conf") shouldBe
          Loaded("included", """INFO The config's include "gone.conf" isn't there, so it's skipped""")
      }
    }

    "an included URL is read, and one that isn't there is logged at INFO, without its login" {
      serving({ get("/name.conf") { call.respondText(named("included")) } }) { port ->
        val base = "http://ops:$SECRET@$LOOPBACK_HOST:$port"
        inDirectory(
          "agent.conf" to
            """
            include "$base/name.conf"
            include url("$base/gone.conf")
            include "$base/gone.conf"
            """,
        ) {
          val line =
            "INFO The config's include \"http://***@$LOOPBACK_HOST:$port/gone.conf\" isn't there, so it's skipped"
          load() shouldBe Loaded("included", line, line)
        }
      }
    }

    // Read again, as the server's next answer is whole, its settings would be there, and the failure gone
    "an included URL whose server fails, or whose first answer breaks off, still fails the load" {
      val requests = AtomicInteger()
      answering({ path ->
        when {
          path == "/broken.conf" -> answer("", status = "500 Internal Server Error")
          requests.incrementAndGet() == 1 -> answer(named("cut"), missing = 10)
          else -> answer(named("cut"))
        }
      }) { port ->
        val base = "http://ops:$SECRET@$LOOPBACK_HOST:$port"
        inDirectory(
          "broken.conf" to """include "$base/broken.conf"""",
          "cut.conf" to """include url("$base/cut.conf")""",
          "outer.conf" to """include "cut.conf"""",
        ) {
          failure("broken.conf") shouldContain "HTTP response code: 500"
          failure("outer.conf") shouldContain "read error: Premature EOF"
          requests.get() shouldBe 1
        }
      }
    }

    // The one kind whose read Typesafe skips when it breaks off
    "an included .properties URL whose answer breaks off is logged at WARN" {
      answering({ answer("${named("cut")}\n", missing = 10) }) { port ->
        val url = "http://$LOOPBACK_HOST:$port/cut.properties"
        inDirectory("agent.conf" to withInclude(url)) {
          load() shouldBe
            Loaded(
              "own",
              "WARN The config's include \"$url\" can't be read, so its settings are left out: " +
                "IOException: Premature EOF",
            )
        }
      }
    }

    // Typesafe skips each file it reads for a name without its extension, whatever its failure
    "a config URL's include with no extension is read, and one of its files that fails is logged at WARN" {
      answering({ path ->
        when (path) {
          "/agent.conf" -> answer("include \"part\"")
          "/part.conf" -> answer(named("included"))
          "/part.json" -> answer("{ ", missing = 10)
          "/requiring.conf" -> answer("${named("own")}, include \"strict\"")
          "/strict.conf" -> answer("include required(\"gone.conf\")")
          else -> answer("", status = "404 Not Found")
        }
      }) { port ->
        val base = "http://$LOOPBACK_HOST:$port"
        loadFrom("$base/agent.conf") shouldBe
          Loaded(
            "included",
            "WARN The config's include \"part\" can't be read, so its settings are left out: " +
              "IOException: Premature EOF",
          )
        loadFrom("$base/requiring.conf") shouldBe
          Loaded(
            "own",
            "WARN The config's include \"strict\" can't be read, so its settings are left out: " +
              "FileNotFoundException: $base/gone.conf",
          )
      }
    }
  }

  // The agent's name as a config sets it, and what its includes logged, each line after its level
  private data class Loaded(
    val name: String,
    val lines: List<String>,
  ) {
    constructor(name: String, vararg lines: String) : this(name, lines.toList())
  }

  // The configs of a test, in a directory of their own
  private class Configs(
    private val directory: File,
  ) {
    fun path(name: String): String = File(directory, name).path

    fun load(name: String = "agent.conf"): Loaded = loadFrom(path(name))

    // The messages of what loading [name] threw
    fun failure(name: String): String {
      var messages = ""
      captureLogs<BaseOptions> {
        val e =
          shouldThrow<ConfigLoadException> { agentOptions(["--config", path(name)], exitOnMissingConfig = false) }
        messages = generateSequence<Throwable>(e) { it.cause }.joinToString { it.message.orEmpty() }
      }
      return messages
    }

    // The line for the include [what], whose [file] can't be read
    fun unread(
      what: String,
      file: String,
      reason: String,
    ): String =
      "WARN The config's include \"$what\" can't be read, so its settings are left out: " +
        "FileNotFoundException: ${path(file)} ($reason)"

    // Runs [block] with the file or directory [name] closed to everyone, or not at all as root, which reads any file
    fun withoutAccess(
      name: String,
      block: () -> Unit,
    ) {
      val file = File(directory, name)
      val isDirectory = file.isDirectory
      file.setReadable(false, false)
      file.setExecutable(false, false)
      try {
        if (!file.canRead()) block()
      } finally {
        file.setReadable(true, true)
        file.setExecutable(isDirectory, true)
      }
    }
  }

  companion object {
    private const val SECRET = "s3cret-include-pw"

    private fun named(name: String) = "agent.name = $name"

    // A config with a name of its own, which the file it includes, if read, replaces
    private fun withInclude(name: String) = "${named("own")}\ninclude \"$name\""

    // Runs [block] with [files], by name, in a directory of their own, whose path a file's DIR stands for
    private fun inDirectory(
      vararg files: Pair<String, String>,
      block: Configs.() -> Unit,
    ) {
      val directory = createTempDirectory("includes").toFile()
      try {
        files.forEach { (name, text) ->
          File(directory, name).apply { parentFile.mkdirs() }.writeText(
            text.trimIndent().replace("DIR", directory.path),
          )
        }
        Configs(directory).block()
      } finally {
        directory.deleteRecursively()
      }
    }

    // Runs [block] with a server that sends what [answer] gives for each request's path, and closes its connection
    private suspend fun answering(
      answer: (path: String) -> String,
      block: suspend (port: Int) -> Unit,
    ) = rawServer(
      respond = { socket ->
        socket.use {
          val request = it.getInputStream().bufferedReader()
          val path = request.readLine().split(" ")[1]
          while (request.readLine()?.isNotEmpty() == true) {
            // Read past each header line
          }
          it.getOutputStream().write(answer(path).toByteArray())
        }
      },
      block = block,
    )

    // An answer whose body is [text], cut short by the [missing] bytes its length counts beyond it
    private fun answer(
      text: String,
      status: String = "200 OK",
      missing: Int = 0,
    ): String = "HTTP/1.1 $status\r\nContent-Length: ${text.length + missing}\r\nConnection: close\r\n\r\n$text"

    private fun loadFrom(config: String): Loaded {
      var name = ""
      val events =
        captureLogs<LoggingIncluder>(Level.INFO) {
          name = agentOptions(["--config", config], exitOnMissingConfig = false).configVals.agent.name
        }
      return Loaded(name, events.map { "${it.level} ${it.formattedMessage}" })
    }
  }
}
