@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigResolveOptions
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.prometheus.agent.HttpConnectProxy
import io.prometheus.agent.discovery.FileDiscoverySource
import io.prometheus.common.AgentValues.labelsProblem
import io.prometheus.common.TestPorts.AGENT_ADMIN_PORT
import io.prometheus.common.TestPorts.AGENT_METRICS_PORT
import io.prometheus.common.TestPorts.PROXY_ADMIN_PORT
import io.prometheus.common.TestPorts.PROXY_AGENT_PORT
import io.prometheus.common.TestPorts.PROXY_METRICS_PORT
import io.prometheus.common.Utils.parseHostPort
import io.prometheus.common.agentOptions
import io.prometheus.common.proxyOptions
import io.prometheus.evals.resolved
import io.prometheus.evals.resolvedEntries
import io.prometheus.evals.scalarContent
import io.prometheus.evals.yamlDocuments
import java.io.File

// What a new user runs first: the example configs, which the Docker quick start fetches at the release's tag, the
// docker run commands the docs give (November #27 and #28), and the compose stacks: the ports they publish, and how
// their agents reach the proxy.
class DocsExamplesTest : StringSpec() {
  private val exampleConfigs by lazy {
    File(EXAMPLES_DIR).listFiles { file -> file.extension == "conf" }.orEmpty().sortedBy { it.name }
  }

  // Each docker run command in the docs, and the file it's in.
  private val dockerRunCommands by lazy {
    docFiles().flatMap { file -> runCommands(file).map { file.path to it } }
  }

  // Each port a compose file publishes, with the file it's in: the repo's own compose files, and the compose snippets
  // in the docs.
  private val composePorts by lazy {
    (composeFiles() + docFiles()).flatMap { file -> publishedPorts(file).map { file.path to it } }
  }

  // The environment of each agent the docs run on its proxy's Docker network, which names the proxy by its container or
  // its service, with the file it's in.
  private val networkAgents by lazy {
    val run =
      dockerRunCommands
        .filter { (_, command) -> command.hasFlag("--network") }
        .map { (path, command) -> path to command.environment() }
    val composed =
      mapOf(
        QUICK_START_COMPOSE to File(QUICK_START_COMPOSE).readText(),
        DOCKER_SNIPPETS to snippetSection(DOCKER_SNIPPETS, "docker-compose-full"),
      ).flatMap { (path, compose) -> serviceEnvironments(compose).map { path to it } }
    (run + composed).filter { (_, environment) -> PROXY_HOSTNAME in environment }
  }

  init {
    // The proxy leaves labels it can't serve out of service discovery, and the agent and the proxy each warn about
    // them, so an example with a number for a label value starts with warnings and loses that label.
    "every example config should load with labels service discovery can serve" {
      exampleConfigs.shouldNotBeEmpty()

      exampleConfigs
        .flatMap { file ->
          labelsOf(file).mapNotNull { (name, labels) -> labelsProblem(labels)?.let { "${file.name} '$name': $it" } }
        }.distinct() shouldBe []
    }

    // The Quick Start's JAR and Homebrew tabs offer examples/agent.conf as a download in place of their agent config,
    // so the starter sets the proxy and the endpoint the tabs show; its other settings are extras a first run can keep.
    "examples/agent.conf should set the proxy and the endpoint the Quick Start's agent config sets" {
      val quickStart = ConfigFactory.parseString(snippetSection(GETTING_STARTED_SNIPPETS, "quick-start-agent"))
      val starter = ConfigFactory.parseFile(File("$EXAMPLES_DIR/agent.conf"))
      ["agent.proxy.hostname", "agent.pathConfigs"].forEach { key ->
        starter.getValue(key).unwrapped() shouldBe quickStart.getValue(key).unwrapped()
      }
    }

    // A BOM holds the app, and the agent in it, to its version, so an older one than the agent is built with would hold
    // the agent's libraries back.
    "the BOMs the docs and the skill have a Maven app import should be at the versions the agent is built with" {
      val catalog = File("gradle/libs.versions.toml").readText()

      fun version(name: String) = Regex("""(?m)^$name = "(.+)"$""").find(catalog)?.groupValues?.get(1).shouldNotBeNull()

      val prometheus = mapOf("prometheus-metrics-bom" to version("prometheus"))
      bomVersions("maven-dependency") shouldBe prometheus
      bomVersions("ktor-maven-dependency") shouldBe prometheus
      bomVersions("maven-grpc-boms") shouldBe
        mapOf("grpc-bom" to version("grpc"), "protobuf-bom" to version("protobufJava"))
      listOf("$WEBSITE_DOCS_DIR/embedded-agent.md", EMBEDDING_REFERENCE).forEach { page ->
        val text = File(page).readText()
        text shouldContain "`io.netty:netty-bom` at ${version("netty")}"
        text shouldContain "`org.jetbrains.kotlin:kotlin-bom` at ${version("kotlin")}"
      }
      File(EMBEDDING_REFERENCE).readText().let { text ->
        text shouldContain "`io.grpc:grpc-bom` ${version("grpc")}"
        text shouldContain "`com.google.protobuf:protobuf-bom` ${version("protobufJava")}"
      }
    }

    // In the Docker quick start, the agent's localhost is its own container, so it gets PROXY_HOSTNAME, the proxy
    // container's name, and simple.conf fetches the proxy's metrics from that host. On one host, without it, they're
    // on localhost. The README runs prom-agent.conf in a container the same way.
    "simple.conf and prom-agent.conf should fetch the proxy's metrics from PROXY_HOSTNAME, or from localhost" {
      PROXY_METRICS_CONFIGS.forEach { config ->
        proxyMetricsUrl(config, emptyMap()) shouldBe "http://localhost:8082/metrics"
        proxyMetricsUrl(config, mapOf("PROXY_HOSTNAME" to "prometheus-proxy")) shouldBe
          "http://prometheus-proxy:8082/metrics"
      }
    }

    // Docker refuses a docker run with both, so a command that has them never starts its container.
    "no docker run command in the docs should combine --rm with --restart" {
      dockerRunCommands.shouldNotBeEmpty()

      dockerRunCommands
        .filter { (_, command) -> command.hasFlag("--rm") && command.hasFlag("--restart") }
        .map { (path, command) -> "$path: $command" } shouldBe []
    }

    // These stacks run on one machine, to try the proxy or a demo, and a port Docker publishes on every interface gets
    // past the host's firewall: the quick start's would give anyone who can reach the host the agents' gRPC port, with
    // no token, every path's metrics, and the admin endpoints (November 23 review, #27). The cloud-proxy example, which
    // publishes the agents' port on purpose, with a token and TLS, is the Cloud Platforms page's, and isn't read.
    "every port a compose file or a compose snippet in the docs publishes should be on 127.0.0.1" {
      composePorts.map { (path, _) -> path } shouldContainAll [QUICK_START_COMPOSE, DOCKER_SNIPPETS]

      composePorts
        .filterNot { (_, entry) -> entry.startsWith(LOOPBACK) }
        .map { (path, entry) -> "$path: $entry" } shouldBe []
    }

    // A docs example may publish the scrape port, for a Prometheus on another host, or the agents' port, for an agent
    // on another host, on every interface, as the Quick Start and the Production Setup do. Nothing off the host needs
    // the admin and metrics ports, which no token or login guards.
    "no docker run command in the docs should publish an admin or metrics port beyond 127.0.0.1" {
      val published = dockerRunCommands.flatMap { (path, command) -> command.publishedPorts().map { path to it } }
      published.map { (_, entry) -> entry.containerPort() } shouldContainAll HOST_ONLY_PORTS

      published
        .filter { (_, entry) -> entry.containerPort() in HOST_ONLY_PORTS && !entry.startsWith(LOOPBACK) }
        .map { (path, entry) -> "$path: $entry" } shouldBe []
    }

    // Docker gives each container the HTTP proxy its own config names (~/.docker/config.json), and the agent goes out
    // through it, but it can't find a container or a service by its name, so the agent never connects (December 27
    // review, #5).
    "every agent the docs run on its proxy's Docker network should reach it without Docker's HTTP proxy" {
      networkAgents.map { (path, _) -> path } shouldContainAll
        [README, LLMS_TXT, DOCKER_SNIPPETS, QUICK_START_COMPOSE]

      networkAgents
        .filterNot { (_, environment) -> connectsDirectly(environment) }
        .map { (path, environment) -> "$path: $environment" } shouldBe []
    }

    // The scripts run a proxy and an agent on this machine to try them, as the compose stacks do, with no token or
    // login.
    "bin/docker-agent.sh and bin/docker-proxy.sh should publish every port on 127.0.0.1" {
      val published =
        DOCKER_SCRIPTS.flatMap { path -> runCommands(File(path)).flatMap { it.publishedPorts() }.map { path to it } }
      published.map { (path, _) -> path }.distinct() shouldBe DOCKER_SCRIPTS

      published
        .filterNot { (_, entry) -> entry.startsWith(LOOPBACK) }
        .map { (path, entry) -> "$path: $entry" } shouldBe []
    }
  }

  // Each path's name and labels: a discovery targets file's entries, as the agent reads them, or a config's
  // pathConfigs, as the agent and the proxy load them. The agent goes first, since it throws on a file it can't load,
  // where the proxy would exit the test JVM.
  private fun labelsOf(file: File): List<Pair<String, String>> =
    if (ConfigFactory.parseFile(file).root().containsKey(DISCOVERY_PATHS_KEY))
      FileDiscoverySource(file.path).read().map { it.name to it.labels }
    else
      [
        agentOptions(["--config", file.path], false).configVals,
        proxyOptions(["--config", file.path]).configVals,
      ].flatMap { configVals -> configVals.agent.pathConfigs.map { it.name to it.labels } }

  // Each docker run command in [file], with its \ continuations joined.
  private fun runCommands(file: File): List<String> =
    file
      .readText()
      .replace(CONTINUATION, " ")
      .lines()
      .filter { DOCKER_RUN.containsMatchIn(it) }
      .map { it.trim().replace(WHITESPACE, " ") }

  // Whether an agent whose container is given [environment] dials its proxy directly, on a host whose Docker config
  // names an HTTP proxy and what to reach without it. Docker sets each variable the container doesn't, in either case.
  private fun connectsDirectly(environment: Map<String, String>): Boolean {
    val proxy = parseHostPort(environment.getValue(PROXY_HOSTNAME), PROXY_AGENT_PORT)
    return HttpConnectProxy.byEndpoint([proxy], "", (DOCKER_HTTP_PROXY + environment)::get) { false }.isEmpty()
  }

  // The environment of each service of the compose file [text], from a list or a map of it.
  private fun serviceEnvironments(text: String): List<Map<String, String>> {
    val services = (yamlDocuments(text).single() as YamlMap).resolved("services") as YamlMap
    return services.resolvedEntries().values.map { service ->
      when (val environment = (service as YamlMap).resolved("environment")) {
        is YamlList -> environment.items.associate { it.scalarContent().orEmpty().variable() }
        is YamlMap -> environment.resolvedEntries().mapValues { (_, value) -> value.scalarContent().orEmpty() }
        else -> emptyMap()
      }
    }
  }

  // [config]'s proxy_metrics url, with [env] standing in for the environment.
  private fun proxyMetricsUrl(
    config: String,
    env: Map<String, String>,
  ): String =
    ConfigFactory
      .parseMap(env)
      .withFallback(ConfigFactory.parseFile(File(config)))
      .resolve(ConfigResolveOptions.noSystem())
      .getConfigList("agent.pathConfigs")
      .single { it.getString("path") == "proxy_metrics" }
      .getString("url")

  private fun docFiles(): List<File> =
    buildList {
      addAll([File(README), File(LLMS_TXT)])
      addAll(File(WEBSITE_DOCS_DIR).walkTopDown().filter { it.isFile && it.extension == "md" }.sortedBy { it.path })
      addAll(File(WEBSITE_SNIPPETS_DIR).listFiles { file -> file.extension == "txt" }.orEmpty().sortedBy { it.name })
    }

  private fun composeFiles(): List<File> =
    buildList {
      addAll(File(COMPOSE_DIR).listFiles { file -> file.extension == "yml" }.orEmpty().sortedBy { it.name })
      addAll(
        File(DEMOS_DIR)
          .listFiles { file -> file.isDirectory }
          .orEmpty()
          .map { File(it, DEMO_COMPOSE) }
          .filter { it.isFile }
          .sortedBy { it.path },
      )
    }

  // The entries of each block-style ports: list in [file], without their quotes and comments, that are in the short
  // syntax every compose file here uses, "[address:]host:container". A Kubernetes manifest's ports, which are maps,
  // aren't.
  private fun publishedPorts(file: File): List<String> =
    buildList {
      var listIndent = NOT_IN_LIST
      file
        .readLines()
        .filterNot { it.isBlank() || it.trim().startsWith("#") }
        .forEach { line ->
          val text = line.trim()
          val indent = line.length - line.trimStart().length
          // A list's entries may sit as deep as its key, or deeper; anything else that deep ends the list.
          when {
            text == "ports:" -> listIndent = indent
            listIndent == NOT_IN_LIST -> Unit
            text.startsWith("- ") && indent >= listIndent -> add(text.listEntry())
            indent <= listIndent -> listIndent = NOT_IN_LIST
          }
        }
    }.filter { PORT_ENTRY.matches(it) }

  // A YAML list entry's value, without its dash, comment, and quotes.
  private fun String.listEntry() =
    removePrefix("- ").substringBefore(" #").trim().removeSurrounding("\"").removeSurrounding("'")

  private fun String.hasFlag(flag: String) = split(WHITESPACE).any { it == flag || it.startsWith("$flag=") }

  // The version each BOM import of a Maven snippet gives, by the BOM's name
  private fun bomVersions(section: String): Map<String, String> =
    BOM_IMPORT
      .findAll(File(EMBEDDING_SNIPPETS).readText().substringAfter("[start:$section]").substringBefore("[end:$section]"))
      .associate { it.groupValues[1] to it.groupValues[2] }

  // The value of each -p or --publish in a docker run command, "[address:][host:]container[/protocol]".
  private fun String.publishedPorts(): List<String> = flagValues("-p", "--publish")

  // The variables a docker run command gives its container.
  private fun String.environment(): Map<String, String> = flagValues("-e", "--env").associate { it.variable() }

  // The value of each [short] or [long] flag in a command, unquoted.
  private fun String.flagValues(
    short: String,
    long: String,
  ): List<String> =
    split(WHITESPACE)
      .zipWithNext()
      .mapNotNull { (flag, value) ->
        when {
          flag == short || flag == long -> value
          flag.startsWith("$long=") -> flag.removePrefix("$long=")
          else -> null
        }
      }.map { it.removeSurrounding("\"").removeSurrounding("'") }

  // NAME=value, as a pair.
  private fun String.variable() = substringBefore("=") to substringAfter("=", "")

  private fun String.containerPort() = substringAfterLast(":").substringBefore("/").toInt()

  // A snippet file's section: the text between its start and end markers.
  private fun snippetSection(
    file: String,
    name: String,
  ): String = File(file).readText().substringAfter("[start:$name]\n").substringBefore("; --8<-- [end:$name]")

  companion object {
    private const val EXAMPLES_DIR = "examples"
    private val PROXY_METRICS_CONFIGS = ["$EXAMPLES_DIR/simple.conf", "$EXAMPLES_DIR/prom-agent.conf"]
    private val DOCKER_SCRIPTS = ["bin/docker-agent.sh", "bin/docker-proxy.sh"]
    private val HOST_ONLY_PORTS =
      [PROXY_METRICS_PORT, PROXY_ADMIN_PORT, AGENT_METRICS_PORT, AGENT_ADMIN_PORT]
    private const val PROXY_HOSTNAME = "PROXY_HOSTNAME"

    // What Docker gives a container, in either case, for the proxies of its config.
    private val DOCKER_HTTP_PROXY =
      mapOf("HTTPS_PROXY" to "http://squid.corp.example:3128", "NO_PROXY" to "corp.example")
        .flatMap { (name, value) -> [name to value, name.lowercase() to value] }
        .toMap()
    private const val DISCOVERY_PATHS_KEY = "paths"
    private const val README = "README.md"
    private const val LLMS_TXT = "llms.txt"
    private const val WEBSITE_DOCS_DIR = "website/prometheus-proxy/docs"
    private const val WEBSITE_SNIPPETS_DIR = "src/test/kotlin/website"
    private const val COMPOSE_DIR = "etc/compose"
    private const val QUICK_START_COMPOSE = "$COMPOSE_DIR/proxy.yml"
    private const val DOCKER_SNIPPETS = "$WEBSITE_SNIPPETS_DIR/DockerExamples.txt"
    private const val EMBEDDING_SNIPPETS = "$WEBSITE_SNIPPETS_DIR/EmbeddedAgentExamples.txt"

    // What the coding-agent skill has an app that embeds the agent do
    private const val EMBEDDING_REFERENCE =
      "plugins/prometheus-proxy/skills/prometheus-proxy/references/embedding.md"

    private const val GETTING_STARTED_SNIPPETS = "$WEBSITE_SNIPPETS_DIR/GettingStarted.txt"
    private const val DEMOS_DIR = "demos"
    private const val DEMO_COMPOSE = "docker/compose.yml"
    private const val LOOPBACK = "127.0.0.1:"
    private const val NOT_IN_LIST = -1

    private val BOM_IMPORT = Regex("""<artifactId>([\w-]+-bom)</artifactId>\s*<version>([^<]+)</version>""")

    // A line that ends in \ continues on the next, as the shell reads a command.
    private val CONTINUATION = Regex("""\\[ \t]*\r?\n""")

    // A command line, in a code block or a tab, that runs a container.
    private val DOCKER_RUN = Regex("""^\s*(?:\$\s+)?docker\s+run\s""")
    private val WHITESPACE = Regex("""\s+""")

    // A compose ports entry in the short syntax: no spaces, and not a map.
    private val PORT_ENTRY = Regex("""[^\s{]\S*""")
  }
}
