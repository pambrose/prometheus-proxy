@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import com.charleskorn.kaml.AnchorsAndAliases
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlScalar
import com.typesafe.config.ConfigFactory
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.prometheus.agent.NoProxy
import io.prometheus.common.TestPorts.PROXY_AGENT_PORT
import io.prometheus.common.Utils.HostPort
import io.prometheus.common.Utils.parseHostPort
import java.io.File
import java.net.URI

// Docker gives every container the HTTP proxy its own config names (~/.docker/config.json's proxies), as HTTPS_PROXY,
// or HTTP_PROXY for a plain HTTP request, which an agent and Grafana follow. A company's HTTP proxy can't resolve a
// compose service's name, so there a demo's agents never connected, and its graphs were empty.
class DemoHttpProxyTest : StringSpec() {
  private val composeFiles by lazy {
    File("demos").listFiles().orEmpty().map { File(it, "docker/compose.yml") }.filter { it.isFile }.sorted()
  }

  init {
    "each demo's agents should reach its proxies directly, whatever HTTP proxy Docker gives their containers" {
      composeFiles.shouldNotBeEmpty()
      assertSoftly {
        for (compose in composeFiles) {
          withClue(compose.path) {
            val agents = clients(compose, DEMO_IMAGES) { agentEndpoints(compose, it) }
            agents.shouldNotBeEmpty()
            // The Go demo's agents go out through an HTTP proxy of the demo's
            agents.filterNot { "HTTPS_PROXY" in it.environment }.flatMap { it.proxied() }.shouldBeEmpty()
          }
        }
      }
    }

    "each demo's Grafana should reach its Prometheus directly too" {
      val grafanas = composeFiles.associateWith { clients(it, GRAFANA_IMAGE) { _ -> dataSources(it) } }
      grafanas.values.flatten().shouldNotBeEmpty()
      assertSoftly {
        grafanas.forEach { (compose, clients) ->
          withClue(compose.path) { clients.flatMap { it.proxied() }.shouldBeEmpty() }
        }
      }
    }

    "the Ktor demo's load balancer should reach the shop directly too" {
      val compose = composeFiles.single { it.path.startsWith("demos/ktor/") }
      val balancers = clients(compose, CADDY_IMAGE) { upstreams(compose) }
      balancers.shouldNotBeEmpty()
      balancers.flatMap { it.proxied() }.shouldBeEmpty()
    }

    // BusyBox's wget reads HTTP_PROXY but not NO_PROXY, and Python's urllib asks a proxy for localhost unless NO_PROXY
    // names it. A check that fails there keeps make up waiting for a container that's up.
    "each demo's health checks should ask their containers directly" {
      assertSoftly {
        for (compose in composeFiles) {
          withClue(compose.path) {
            services(compose).filterNot { (_, service) -> asksDirectly(service) }.map { it.first }.shouldBeEmpty()
          }
        }
      }
    }
  }

  // A service of a demo, and the other services it connects to
  private class Client(
    val service: String,
    val environment: Map<String, String>,
    val endpoints: List<HostPort>,
  ) {
    // The ones it would reach through Docker's HTTP proxy
    fun proxied(): List<String> {
      val noProxy = NoProxy(environment["NO_PROXY"].orEmpty())
      return endpoints.filterNot(noProxy::covers).map { "$service goes to ${it.host} through it" }
    }
  }

  // The services of a demo that run an image whose name starts so and, as [endpoints] reads one, connect to any other
  private fun clients(
    compose: File,
    image: String,
    endpoints: (YamlMap) -> List<HostPort>,
  ): List<Client> =
    services(compose)
      .filter { (_, service) -> imageOf(service).startsWith(image) }
      .map { (name, service) -> Client(name, environment(service), endpoints(service)) }
      .filter { it.endpoints.isNotEmpty() }

  private fun services(compose: File): List<Pair<String, YamlMap>> =
    (YAML.parseToYamlNode(compose.readText()) as YamlMap)
      .get<YamlMap>("services")
      ?.entries
      .orEmpty()
      .map { (name, service) -> name.content to service as YamlMap }

  private fun imageOf(service: YamlMap) = service.get<YamlScalar>("image")?.content.orEmpty()

  // Whether a service's health check, if it has one, stays off Docker's HTTP proxy. Zipkin's image brings its own,
  // which doesn't, so its service has to replace it.
  private fun asksDirectly(service: YamlMap): Boolean {
    val check = service.get<YamlMap>("healthcheck")?.get<YamlList>("test")
    val test = check?.items.orEmpty().map { (it as YamlScalar).content }
    return when {
      "wget" in test -> test.windowed(2).any { it == ["-Y", "off"] }
      "python" in test -> "localhost" in environment(service)["NO_PROXY"].orEmpty().split(',')
      else -> test.isNotEmpty() || !imageOf(service).startsWith(ZIPKIN_IMAGE)
    }
  }

  private fun environment(service: YamlMap): Map<String, String> =
    service
      .get<YamlMap>("environment")
      ?.entries
      .orEmpty()
      .entries
      .associate { (key, value) -> key.content to DEFAULTED.replace((value as YamlScalar).content, "$1") }

  // The proxies an agent's service names in its environment, or in the config it mounts
  private fun agentEndpoints(
    compose: File,
    service: YamlMap,
  ): List<HostPort> {
    val environment = environment(service)
    val named =
      environment["PROMETHEUS_PROXY"]?.split(',')
        ?: environment["AGENT_CONFIG"]?.let { configured(compose, service, it) }.orEmpty()
    return named.map { parseHostPort(it, PROXY_AGENT_PORT) }
  }

  // The data sources a demo gives its Grafana
  private fun dataSources(compose: File): List<HostPort> =
    File(compose.parentFile.parentFile, "grafana/provisioning/datasources")
      .listFiles()
      .orEmpty()
      .flatMap { file -> DATA_SOURCE_URL.findAll(file.readText()).map { URI(it.groupValues[1]) } }
      .map { HostPort(it.host, it.port) }

  // The servers a demo's Caddyfile has Caddy send requests to
  private fun upstreams(compose: File): List<HostPort> =
    UPSTREAMS
      .findAll(File(compose.parentFile.parentFile, "config/Caddyfile").readText())
      .flatMap { it.groupValues[1].split(' ') }
      .map { parseHostPort(it, HTTP_PORT) }
      .toList()

  // The proxies the agent's config names, read from the file the service mounts at [path]
  private fun configured(
    compose: File,
    service: YamlMap,
    path: String,
  ): List<String> {
    val mounts = service.get<YamlList>("volumes")?.items.orEmpty().map { (it as YamlScalar).content.split(':') }
    val file = File(compose.parentFile, mounts.single { it[1] == path }.first())
    val proxy = ConfigFactory.parseFile(file).getConfig("agent.proxy")
    return if (proxy.hasPath("endpoints")) proxy.getStringList("endpoints") else [proxy.getString("hostname")]
  }

  companion object {
    private const val DEMO_IMAGES = "prometheus-proxy-demo/"
    private const val GRAFANA_IMAGE = "grafana/grafana:"
    private const val CADDY_IMAGE = "caddy:"
    private const val ZIPKIN_IMAGE = "openzipkin/zipkin:"
    private const val HTTP_PORT = 80
    private val UPSTREAMS = Regex("""reverse_proxy ([^{\n]*[^{\s])""")
    private val DATA_SOURCE_URL = Regex("""^\s+url: (\S+)$""", RegexOption.MULTILINE)
    private val YAML = Yaml(configuration = YamlConfiguration(anchorsAndAliases = AnchorsAndAliases.Permitted()))

    // A value compose takes from the environment, and its default
    private val DEFAULTED = Regex("""\$\{\w+:-([^}]*)}""")
  }
}
