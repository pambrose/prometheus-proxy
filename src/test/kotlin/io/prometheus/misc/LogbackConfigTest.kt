@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.core.status.Status
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.io.File
import java.net.URI
import java.net.URL
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class LogbackConfigTest : StringSpec() {
  // Configures a LoggerContext of its own from [configUrl], hands it to [check], and stops it
  private fun <T> configured(
    configUrl: URL,
    check: (LoggerContext) -> T,
  ): T {
    val context = LoggerContext()
    try {
      JoranConfigurator().apply { this.context = context }.doConfigure(configUrl)
      return check(context)
    } finally {
      context.stop()
    }
  }

  // Logback prints its whole internal status list (~30 "|-INFO in ch.qos.logback..." lines) at startup
  // whenever configuring recorded a WARN or ERROR status, so a config that records none starts silently.
  private fun warningsFrom(configUrl: URL): List<String> =
    configured(configUrl) { context ->
      context.statusManager.copyOfStatusList
        .filter { it.effectiveLevel >= Status.WARN }
        .map { it.message }
    }

  // src/shadow/resources/logback.xml as the fat JARs load it, a jar: URL
  private fun bundledConfig(): URL {
    val jar = File.createTempFile("logback-config", ".jar").apply { deleteOnExit() }
    JarOutputStream(jar.outputStream()).use { out ->
      out.putNextEntry(JarEntry("logback.xml"))
      out.write(File("src/shadow/resources/logback.xml").readBytes())
      out.closeEntry()
    }
    return URI("jar:${jar.toURI()}!/logback.xml").toURL()
  }

  private val dockerConfig: URL = File("logback/docker-logback.xml").toURI().toURL()

  init {
    // The fat JARs load src/shadow/resources/logback.xml as a jar: URL, which logback can't watch, so a
    // scan="true" there records two WARNs and every start of the proxy or agent printed the status list.
    "bundled logback.xml should configure from inside a JAR without warnings" {
      warningsFrom(bundledConfig()).shouldBeEmpty()
    }

    // The external example is meant for -Dlogback.configurationFile, where it is a file on disk and its
    // scan="true" can reload edits without the status-list noise.
    "logback/docker-logback.xml should configure from a file on disk without warnings" {
      warningsFrom(dockerConfig).shouldBeEmpty()
    }

    // The JDK's HTTP client logs each request's headers at FINE, a config URL's Authorization header among them, and
    // LevelChangePropagator gives java.util.logging the level Logback gives a logger, so with the root at DEBUG the
    // credentials reached the log. A logger's own level is one the root's doesn't change.
    "both logback configs should give the JDK's HTTP client logger a level of its own, INFO" {
      listOf(bundledConfig(), dockerConfig).forEach { config ->
        configured(config) { it.getLogger(JDK_HTTP_LOGGER).level } shouldBe Level.INFO
      }
    }

    // --log_level sets the io.prometheus logger's level (Utils.setLogLevel), which a logger under it follows only while
    // it has no level of its own. Both configs gave AgentHttpService INFO, so at debug its per-scrape lines never
    // showed, and at error or off its warnings still did (December 16 review, #51).
    "every io.prometheus logger in both logback configs should follow the level --log_level sets" {
      listOf(bundledConfig(), dockerConfig).forEach { config ->
        listOf(Level.DEBUG, Level.OFF).forEach { level ->
          // The loggers that don't follow it, by name, with the level they keep
          configured(config) { context ->
            context.getLogger(PROJECT_LOGGER).level = level
            val names = context.loggerList.map { it.name }.filter { it.startsWith("$PROJECT_LOGGER.") }
            (names + AGENT_HTTP_SERVICE)
              .associateWith { context.getLogger(it).effectiveLevel }
              .filterValues { it != level }
          } shouldBe emptyMap()
        }
      }
    }
  }

  companion object {
    private const val JDK_HTTP_LOGGER = "sun.net.www.protocol.http.HttpURLConnection"
    private const val PROJECT_LOGGER = "io.prometheus"
    private const val AGENT_HTTP_SERVICE = "io.prometheus.agent.AgentHttpService"
  }
}
