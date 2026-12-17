@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.prometheus.agent.AgentOptions
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createTempDirectory
import kotlin.io.path.createTempFile

// How the options read what they're given (December 16 review, #48, #49, #50, #53): a flag in an @file or in quotes,
// a -D value as written, a config file of any name, and the built-in defaults whatever the thread's context class
// loader. A config file is read by embedded agent options, which throw where a standalone process's would exit the JVM.
class OptionsInputTest : StringSpec() {
  init {
    // JCommander reads the arguments an @file lists, and strips an argument's quotes, so a flag given either way is
    // set. Whether it was given was read from the raw arguments, which held neither, so the flag lost to its
    // environment variable or the config.
    "a flag given in an @file, or quoted, should count as given" {
      val argsFile = createTempFile("options", ".args").toFile().apply { writeText("--tf-disabled\n-r\n") }
      try {
        val fromFile = proxyOptions(["@${argsFile.absolutePath}"])
        fromFile.transportFilterDisabled.shouldBeTrue()
        fromFile.adminEnabled.shouldBeTrue()
        proxyOptions(["\"--metrics\""]).metricsEnabled.shouldBeTrue()
      } finally {
        argsFile.delete()
      }
    }

    // A -D value is taken as written. Read as a line of a .properties file, a backslash was an escape: C:\certs\ca.pem
    // became C:certsca.pem, pa\ss became pass, and \u00zz stopped startup as a malformed escape.
    "a -D value should keep its backslashes" {
      val trust = """C:\certs\ca.pem"""
      val password = """pa\ss\tword"""
      val username = """ops\u00zz"""
      val options =
        proxyOptions(
          [
            "-Dproxy.tls.trustCertCollectionFilePath=$trust",
            "-Dproxy.dashboard.password=$password",
            "-Dproxy.dashboard.username=$username",
          ],
        )
      options.trustCertCollectionFilePath shouldBe trust
      options.configVals.proxy.dashboard.password shouldBe password
      options.configVals.proxy.dashboard.username shouldBe username
      options.dynamicParams.keys shouldBe
        setOf("proxy.tls.trustCertCollectionFilePath", "proxy.dashboard.password", "proxy.dashboard.username")
    }

    // A file is read as named, as HOCON unless its extension names another syntax. Typesafe's parseFileAnySyntax took
    // a name without a .conf, .json, or .properties extension for a basename, and looked for agent.hocon.conf, so a
    // .hocon file, or a mounted secret with no extension, couldn't be read.
    "a config file with any other extension, or none, should be read as HOCON" {
      [".hocon", ".cfg", ""].forEach { suffix ->
        agentOptionsFromConfig("agent { name = from-file }", suffix = suffix).agentName shouldBe "from-file"
      }
    }

    // .props is a properties file, as it is for a config URL: HOCON would refuse this value's braces
    "a .props config file should be read as properties" {
      agentOptionsFromConfig("agent.name = from{props}", suffix = ".props").agentName shouldBe "from{props}"
    }

    // A name that isn't a file is a basename, so --config agent reads agent.conf
    "a config name that isn't a file should be read as a basename" {
      val dir = createTempDirectory("config-basename").toFile()
      try {
        File(dir, "agent.conf").writeText("agent { name = from-basename }")
        agentOptions(["--config", File(dir, "agent").absolutePath], exitOnMissingConfig = false)
          .agentName shouldBe "from-basename"
      } finally {
        dir.deleteRecursively()
      }
    }

    // The agent's defaults, its reference.conf, come through its own class loader too, so an agent started on a thread
    // whose context class loader can't see the agent's jar, as a ForkJoinPool thread's can't in a Spring Boot fat JAR,
    // or that has none, still has the lists ConfigVals requires.
    "an in-memory config should get the defaults whatever the thread's context class loader" {
      [null, ClassLoader.getPlatformClassLoader()].forEach { contextLoader ->
        val outcome = AtomicReference<Result<AgentOptions>>()
        Thread { outcome.set(runCatching { AgentOptions(ConfigFactory.parseString("agent.name = in-memory")) }) }
          .apply {
            contextClassLoader = contextLoader
            start()
            join()
          }
        outcome.get().exceptionOrNull().shouldBeNull()
        outcome.get().getOrThrow().configVals.agent.filters.shouldBeEmpty()
      }
    }
  }
}
