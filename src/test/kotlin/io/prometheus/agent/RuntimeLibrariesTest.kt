@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import com.google.protobuf.RuntimeVersion
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.prometheus.Agent
import io.prometheus.agent.RuntimeLibraries.Library
import io.prometheus.agent.RuntimeLibraries.isAtLeast
import io.prometheus.common.thrownByStart
import java.io.File
import java.io.InputStream
import java.net.URLClassLoader
import java.util.function.Supplier

// An embedded agent refuses to start on a library its app holds below the version it runs on, as Spring Boot 4.0 and
// 4.1 set kotlinx-coroutines and the Prometheus client, naming the property that sets it.
class RuntimeLibrariesTest : StringSpec() {
  // The checked libraries, with the arguments as the versions found, a null one as one that can't be read
  private fun libraries(
    coroutines: String? = null,
    prometheus: String? = null,
    protobuf: String? = null,
    netty: String? = null,
  ) = RuntimeLibraries
    .installed()
    .zip(listOf(coroutines, prometheus, protobuf, netty)) { library, version ->
      Library(library.name, library.minimum, library.springBootProperty, library.springBootReleases, version)
    }

  // This JVM's class path without the class [missing], as an older release of its library lacks it, and with the Netty
  // modules of [netty] at the versions it gives
  private class ClassPathWithout(
    private val missing: String,
    private val netty: Map<String, String>,
  ) : URLClassLoader(
      System
        .getProperty("java.class.path")
        .split(File.pathSeparator)
        .map { File(it).toURI().toURL() }
        .toTypedArray(),
      // The platform's loader is the parent, so every class but the JDK's is loaded again
      ClassLoader.getPlatformClassLoader(),
    ) {
    override fun findClass(name: String): Class<*> =
      if (name == missing) throw ClassNotFoundException(name) else super.findClass(name)

    override fun getResourceAsStream(name: String): InputStream? =
      netty.entries
        .firstOrNull { (module, _) -> name == "META-INF/maven/io.netty/$module/pom.properties" }
        ?.let { (_, version) -> "version=$version".byteInputStream() }
        ?: super.getResourceAsStream(name)
  }

  // Why an embedded agent refuses to start in a JVM whose libraries lack the class [missing], or null when it doesn't
  private fun refusalWithout(
    missing: String,
    netty: Map<String, String> = emptyMap(),
  ): String? =
    ClassPathWithout(missing, netty).use { classPath ->
      val problems = classPath.loadClass(LibraryProblems::class.java.name).getDeclaredConstructor().newInstance()
      (problems as Supplier<*>).get() as String?
    }

  init {
    "the versions this JVM has are read, and are ones the agent runs on" {
      val versions = RuntimeLibraries.installed().associate { it.name to it.version }

      versions["kotlinx-coroutines"].shouldNotBeNull()
      versions["the Prometheus Java client"].shouldNotBeNull()
      versions["protobuf-java"] shouldBe "${RuntimeVersion.MAJOR}.${RuntimeVersion.MINOR}.${RuntimeVersion.PATCH}"
      // Read only where the agent's gRPC can't run on it
      versions["Netty"].shouldBeNull()
      RuntimeLibraries.requireSupported()
    }

    "Spring Boot 4.2's versions pass" {
      RuntimeLibraries.requireSupported(
        libraries(coroutines = "1.11.0", prometheus = "1.10.0", protobuf = "4.36.2"),
      )
    }

    "Spring Boot 4.1.1's kotlinx-coroutines is refused, naming kotlin-coroutines.version" {
      val refused =
        shouldThrow<IllegalStateException> {
          RuntimeLibraries.requireSupported(libraries(coroutines = "1.10.2", prometheus = "1.7.0"))
        }

      refused.message shouldBe
        "The agent needs kotlinx-coroutines 1.11.0 or later, and finds 1.10.2, which the app's dependency " +
        "management sets, as Spring Boot 4.0 and 4.1 do, or a library it lists before the agent. Set it to 1.11.0 or " +
        "later in the app's build, with Spring Boot through its kotlin-coroutines.version property."
    }

    "Spring Boot 4.0's versions are both refused, in one message naming both properties" {
      val refused =
        shouldThrow<IllegalStateException> {
          RuntimeLibraries.requireSupported(libraries(coroutines = "1.10.2", prometheus = "1.4.3"))
        }

      refused.message shouldBe
        "The agent needs kotlinx-coroutines 1.11.0 or later, and finds 1.10.2, which the app's dependency " +
        "management sets, as Spring Boot 4.0 and 4.1 do, or a library it lists before the agent. Set it to 1.11.0 or " +
        "later in the app's build, with Spring Boot through its kotlin-coroutines.version property. The agent needs " +
        "the Prometheus Java client 1.7.0 or later, and finds 1.4.3, which the app's dependency management sets, as " +
        "Spring Boot 4.0 and 4.1.0 do, or a library it lists before the agent. Set it to 1.7.0 or later in the app's " +
        "build, with Spring Boot through its prometheus-client.version property."
    }

    "Spring Boot 4.1.0's Prometheus client is refused" {
      libraries(coroutines = "1.11.0", prometheus = "1.5.1").mapNotNull { it.problem() } shouldHaveSize 1
    }

    // The protoc the messages are generated with, held back on purpose (gradle/libs.versions.toml), so an app whose
    // MySQL driver or Google Cloud BOM brings an older protobuf-java than the agent's own still runs the agent. The
    // docs' pages and startAsyncAgent's KDoc give this version.
    "the oldest protobuf-java the agent runs on is 4.31.1, and an older one is refused, naming it" {
      RuntimeLibraries.MIN_PROTOBUF shouldBe "4.31.1"
      RuntimeLibraries.requireSupported(libraries(protobuf = "4.31.1"))

      shouldThrow<IllegalStateException> { RuntimeLibraries.requireSupported(libraries(protobuf = "4.30.2")) }
        .message shouldBe
        "The agent needs protobuf-java 4.31.1 or later, and finds 4.30.2, which the app's dependency management " +
        "sets, or a library it lists before the agent. Set it to 4.31.1 or later in the app's build, with Spring " +
        "Boot through its protobuf-java.version property."
    }

    "protobuf-java 3.x, which has no version to read, is refused as 3.x" {
      refusalWithout("com.google.protobuf.RuntimeVersion").shouldNotBeNull() shouldContain
        "The agent needs protobuf-java 4.31.1 or later, and finds 3.x"
    }

    // The cases below are of class paths with which the agent started and never connected.
    "Spring Boot 4.0.7's Netty is refused, naming netty.version" {
      val spring = mapOf("netty-common" to "4.2.15.Final", "netty-codec-base" to "4.2.15.Final")

      refusalWithout("io.netty.handler.codec.AdaptiveCumulator", spring) shouldBe
        "The agent needs Netty 4.2.16.Final or later, and finds 4.2.15.Final, which the app's dependency management " +
        "sets, as Spring Boot 4.0.7 and earlier do, or a library it lists before the agent. Set it to 4.2.16.Final " +
        "or later in the app's build, with Spring Boot through its netty.version property."
    }

    // Each class is one netty-common 4.1 lacks: Redisson 3 and Lettuce 6 leave the agent's netty-codec-http2 without
    // the first, and Azure's HTTP client its netty-transport without the second.
    "an older netty-common is refused beside the agent's netty-codec-base, as a library listed first leaves them" {
      [
        "io.netty.util.LeakPresenceDetector",
        "io.netty.util.concurrent.ThreadAwareExecutor",
      ].forEach { missing ->
        refusalWithout(missing, mapOf("netty-common" to "4.1.125.Final")).shouldNotBeNull() shouldStartWith
          "The agent needs Netty 4.2.16.Final or later, and finds 4.1.125.Final, "
      }
    }

    // A library can name netty-codec-base and not netty-common, which then comes at the agent's version.
    "an older netty-codec-base is refused beside the agent's netty-common" {
      refusalWithout("io.netty.handler.codec.AdaptiveCumulator", mapOf("netty-codec-base" to "4.2.10.Final"))
        .shouldNotBeNull() shouldStartWith "The agent needs Netty 4.2.16.Final or later, and finds 4.2.10.Final, "
    }

    // As where the app's own jar holds Netty's classes, without the files that give its version
    "a class gRPC or Netty can't load without is named when no Netty version is too old" {
      refusalWithout("io.netty.util.LeakPresenceDetector").shouldNotBeNull() shouldContain "LeakPresenceDetector"
    }

    // Spring Boot 4.1.0's gRPC runs on a Netty the agent's own gRPC can't.
    "an older Netty passes when gRPC runs on it" {
      refusalWithout("no.such.Class", mapOf("netty-common" to "4.2.10.Final", "netty-codec-base" to "4.2.10.Final"))
        .shouldBeNull()
    }

    // An app can hold gRPC or Netty at a later release than the agent's, where a class the check loads may be gone.
    "a class that no longer exists by its name isn't taken for an old Netty" {
      refusalWithout("io.netty.channel.nio.NioEventLoop").shouldBeNull()
    }

    "a version that can't be read passes" {
      RuntimeLibraries.requireSupported(libraries(coroutines = null, prometheus = null))
      libraries(coroutines = null, prometheus = "1.4.3").first().problem().shouldBeNull()
    }

    "a version compares by its leading dotted numbers" {
      isAtLeast("1.11.0", "1.11.0").shouldBeTrue()
      isAtLeast("1.11.1", "1.11.0").shouldBeTrue()
      isAtLeast("1.12", "1.11.0").shouldBeTrue()
      isAtLeast("2.0.0", "1.11.0").shouldBeTrue()
      isAtLeast("1.11.0-RC2", "1.11.0").shouldBeTrue()
      isAtLeast("1.11", "1.11.0").shouldBeTrue()

      isAtLeast("1.10.2", "1.11.0").shouldBeFalse()
      isAtLeast("1.9.99", "1.11.0").shouldBeFalse()
      isAtLeast("1.10.2-RC", "1.11.0").shouldBeFalse()
      isAtLeast("0.11.0", "1.11.0").shouldBeFalse()
    }

    // The cases above call requireSupported themselves, so an embedded start that skipped it passed them all, and an
    // app on Spring Boot 4.0 or 4.1 started an agent that failed once it ran, and never served. Each way to start one
    // refuses, before it builds the agent; startIfConfigured logs the refusal and tells its onFailure handlers.
    "an embedded start should refuse an app's kotlinx-coroutines below the agent's, however it starts the agent" {
      val tooOld = libraries(coroutines = "1.10.2", prometheus = RuntimeLibraries.MIN_PROMETHEUS_CLIENT)
      val heard = mutableListOf<Exception>()
      val config =
        embeddedAgent {
          proxy = "localhost:1"
          onFailure { _, e -> heard += e }
        }

      mockkObject(RuntimeLibraries)
      try {
        every { RuntimeLibraries.installed() } returns tooOld

        val refusals =
          [
            thrownByStart { config.start(logBanner = false) },
            thrownByStart { Agent.startAsyncAgent(config.toConfig(), logBanner = false) },
          ]
        val kept = config.startIfConfigured(logBanner = false) { _, e -> heard += e }
        kept?.shutdown()
        kept.shouldBeNull()

        (refusals + heard).forEach { refusal ->
          refusal.shouldBeInstanceOf<IllegalStateException>().message shouldContain "kotlin-coroutines.version"
        }
        // The builder's handler, then the call's
        heard.size shouldBe 2
      } finally {
        unmockkObject(RuntimeLibraries)
      }
    }

    "a version with no leading number can't be compared, and passes" {
      isAtLeast("unknown", "1.11.0").shouldBeTrue()
      isAtLeast("", "1.11.0").shouldBeTrue()
    }
  }
}

/** Why the agent refuses the libraries of the class path that loads this, or null when it doesn't. */
class LibraryProblems : Supplier<String?> {
  override fun get(): String? = runCatching { RuntimeLibraries.requireSupported() }.exceptionOrNull()?.message
}
