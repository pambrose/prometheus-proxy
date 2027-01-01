@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction", "UndocumentedPublicProperty")

package io.prometheus.containers.support

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.kotest.assertions.nondeterministic.continually
import io.kotest.assertions.nondeterministic.continuallyConfig
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodeURLParameter
import io.prometheus.common.TestPorts.NGINX_PORT
import io.prometheus.common.TestPorts.PROMETHEUS_PORT
import io.prometheus.common.TestPorts.PROXY_HTTP_PORT
import io.prometheus.common.TestPorts.PROXY_METRICS_PORT
import org.slf4j.LoggerFactory
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.BindMode
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.output.Slf4jLogConsumer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.containers.wait.strategy.WaitStrategy
import org.testcontainers.images.builder.ImageFromDockerfile
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.MountableFile
import java.nio.file.Path
import java.util.concurrent.Future
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Shared factories and helpers for the Testcontainers end-to-end suite.
 *
 * Every spec in `io.prometheus.containers` is gated on [containerTestsEnabled]; the Makefile and the
 * `container-tests` GitHub workflow set `RUN_CONTAINER_TESTS=true`, and with it set the Gradle test task builds the fat
 * JARs first. The proxy and agent images are built from the `etc/docker` Dockerfiles via [proxyImage] / [agentImage],
 * one shared instance each, so every spec in the JVM uses one build of each image, and Docker's layer cache reuses the
 * unchanged steps across runs.
 */
@Suppress("TooManyFunctions")
object ContainerTestSupport {
  private const val PROXY_ALIAS = "proxy-host"
  private const val AGENT_ALIAS = "agent"
  private const val PROMETHEUS_ALIAS = "prometheus"
  private const val PROMETHEUS_YML = "/etc/prometheus/prometheus.yml"
  const val METRICS_STUB_ALIAS = "metrics-stub"

  private val logger = logger {}

  /** The default nginx document root path the metrics stub serves its exposition file from. */
  const val NGINX_METRICS_DEST = "/usr/share/nginx/html/metrics"

  /**
   * The image every nginx stub runs. Pinned rather than the floating `nginx:alpine`, so container runs are
   * reproducible; the same version as the reverse-proxy example in `nginx/docker/Dockerfile`. Pinned by digest too,
   * since `1.31-alpine` moves with every nginx 1.31.x and Alpine rebuild: the digest is the image's multi-platform
   * index (`docker buildx imagetools inspect <image:tag>` prints it), so update the tag and digest together.
   * Testcontainers pulls the digest, and the tag is there for the reader.
   */
  const val NGINX_IMAGE =
    "nginx:1.31-alpine@sha256:25a0ee122bb000ec1286aa01f6dd34c8e01fb1a2c730e723398c513093cdc2c8"

  /**
   * The Prometheus image the end-to-end specs scrape through. Pinned for the same reason as [NGINX_IMAGE]: the floating
   * `latest` changed what the suite tested without any change here, and a tag can be pushed again. Bump it
   * deliberately, since the specs check PromQL results and the HTTP service-discovery contract, and with the
   * `Makefile`'s `PROMETHEUS_IMAGE`, whose promtool checks the alerting rules (`CiHygieneTest` checks they match).
   */
  const val PROMETHEUS_IMAGE =
    "prom/prometheus:v3.14.0@sha256:5ce7540c3c00ef4ab0c9d2c995c6a5b9c421f44b4a115d97a2c7af3b1c21cbb0"

  /**
   * Release 4.6.0's agent, the last before the stream keepalives, path notices, and agent screens, which the nginx
   * demo's `agent-legacy` runs (`demos/nginx/docker/compose.yml`, the same digest), and which Dependabot leaves alone
   * there. `ContainersLegacyAgentTest` runs it against the checkout's proxy. Keep it at 4.6.0 with the demo's.
   */
  const val LEGACY_AGENT_IMAGE =
    "pambrose/prometheus-agent:4.6.0@sha256:283aa633dcc0b243db067078b3fbd346a5ae7725a91f2d1152a34d67da2e6729"

  /** The proxy's count of agent connections, as its metrics name the sample. */
  const val PROXY_CONNECTS = "proxy_connect_count_total"

  /** The proxy's count of agent connections ended by a stream's end, as its metrics name the sample. */
  const val PROXY_STREAMS_ENDED = """proxy_agent_disconnects_total{reason="stream_terminated"}"""

  /** True only when `RUN_CONTAINER_TESTS=true`; otherwise every spec registers a single disabled placeholder. */
  fun containerTestsEnabled(): Boolean = System.getenv("RUN_CONTAINER_TESTS") == "true"

  /** Stable tag for the proxy image the suite builds. See the comment on [proxyImage]. */
  const val PROXY_TEST_IMAGE = "prometheus-proxy-test/proxy:latest"

  /** Stable tag for the agent image the suite builds. See the comment on [proxyImage]. */
  const val AGENT_TEST_IMAGE = "prometheus-proxy-test/agent:latest"

  // ONE ImageFromDockerfile per JVM, under a STABLE tag that outlives the run.
  //
  // Two leaks live here and they have opposite causes, so the fix for one does not address the other.
  //
  // The first was one instance per container. These were once functions used as default parameter
  // values, so every container built its own -- and ContainersScalingTest constructs one agent
  // container per agent, so a single run minted a tag per agent plus one per proxy. Sharing one
  // instance is the documented way to build once and reuse: the value is a Future<String> that
  // resolves on first use, so N containers share one build and one tag.
  //
  // The second is the no-arg constructor, which mints a random `localhost/testcontainers/<hash>:latest`
  // tag and registers a shutdown hook to delete it. The hook *working* is the problem: dropping the tag
  // strands its content as a dangling ~591MB image that nothing prunes, so every clean run leaked one
  // per image (21 of them, 4.16GB, measured before this change). A stable tag plus deleteOnExit=false
  // inverts that: the tag outlives the run, so the image it names is never stranded by its own run.
  //
  // A third leak outlived that fix. The build cache only helps when the jar is unchanged, and a new commit
  // changes it (BuildConfig.BUILD_TIME is the commit's time; it was each build's, which changed the jar on
  // every run), so the build misses the COPY cache, moves the tag to a new image, and strands the previous
  // one (with its classic-builder intermediates): one ~591MB dangling image per image each time.
  // [buildReplacingPrevious] removes the image the tag used to name once the new build has taken the tag.
  //
  // Keeping the tags also puts them outside bin/docker-clean-tests.sh's localhost/testcontainers/
  // selector by construction, so routine cleanup cannot undo the reuse; `docker-clean --built` removes
  // them on the rare occasion a cold rebuild is wanted.
  val proxyImage: ImageFromDockerfile by lazy {
    ImageFromDockerfile(PROXY_TEST_IMAGE, false)
      .withFileFromPath("Dockerfile", Path.of("etc/docker/proxy.Dockerfile"))
      .withFileFromPath("build/libs/prometheus-proxy.jar", Path.of("build/libs/prometheus-proxy.jar"))
      .buildReplacingPrevious(PROXY_TEST_IMAGE)
  }

  val agentImage: ImageFromDockerfile by lazy {
    ImageFromDockerfile(AGENT_TEST_IMAGE, false)
      .withFileFromPath("Dockerfile", Path.of("etc/docker/agent.Dockerfile"))
      .withFileFromPath("build/libs/prometheus-agent.jar", Path.of("build/libs/prometheus-agent.jar"))
      .buildReplacingPrevious(AGENT_TEST_IMAGE)
  }

  /**
   * Builds the image now and removes the image [tag] named before the build, if the build moved the tag.
   *
   * The build resolves the Future, so every container that later uses this instance reuses the result
   * without building again.
   *
   * Testcontainers builds with the classic builder, which commits an untagged intermediate image per
   * Dockerfile step. On the containerd image store, removing the old top image does not cascade to them:
   * its parent just turns dangling. So the old image's untagged ancestors are removed one by one, top down.
   * Every removal is a plain `rmi` without force, so the walk stops at the first image Docker refuses: the
   * cached steps the new build shares, or an image still backing a container (a concurrent run), which
   * is left for `make docker-clean`. It also stops at the first tagged ancestor, the base image.
   */
  private fun ImageFromDockerfile.buildReplacingPrevious(tag: String): ImageFromDockerfile {
    val client = DockerClientFactory.instance().client()

    fun inspect(image: String) = runCatching { client.inspectImageCmd(image).exec() }.getOrNull()

    val previousId = inspect(tag)?.id
    get()
    if (previousId != null && previousId != inspect(tag)?.id) {
      val removed =
        generateSequence(inspect(previousId)) { image -> image.parent?.takeIf { it.isNotEmpty() }?.let(::inspect) }
          .takeWhile { image -> image.id == previousId || image.repoTags.isNullOrEmpty() }
          .takeWhile { image -> runCatching { client.removeImageCmd(checkNotNull(image.id)).exec() }.isSuccess }
          .count()
      logger.info { "Removed $removed image(s) left by the previous $tag build $previousId" }
    }
    return this
  }

  fun logConsumer(name: String): Slf4jLogConsumer =
    Slf4jLogConsumer(LoggerFactory.getLogger("container.$name")).withPrefix(name)

  /**
   * An nginx ([NGINX_IMAGE]) container serving one or more classpath exposition files.
   *
   * @param files map of classpath resource → container path (defaults to serving `metrics.txt` at `/metrics`).
   */
  fun metricsStub(
    network: Network,
    alias: String = METRICS_STUB_ALIAS,
    files: Map<String, String> = mapOf("containers/metrics.txt" to NGINX_METRICS_DEST),
    waitPath: String = "/metrics",
  ): GenericContainer<*> =
    GenericContainer<Nothing>(NGINX_IMAGE).apply {
      withNetwork(network)
      withNetworkAliases(alias)
      files.forEach { (resource, dest) -> withClasspathResourceMapping(resource, dest, BindMode.READ_ONLY) }
      withExposedPorts(NGINX_PORT)
      withLogConsumer(logConsumer(alias))
      waitingFor(Wait.forHttp(waitPath).forPort(NGINX_PORT))
    }

  /**
   * @param alias network alias this proxy answers to. Two proxies in one spec MUST take distinct
   *   aliases: sharing one makes Docker's embedded DNS round-robin between them non-deterministically,
   *   which silently turns an endpoint-selection test into a coin flip.
   */
  fun proxyContainer(
    network: Network,
    image: ImageFromDockerfile = proxyImage,
    alias: String = PROXY_ALIAS,
    env: Map<String, String> = emptyMap(),
    exposedPorts: List<Int> = [PROXY_HTTP_PORT],
    hostFiles: Map<String, String> = emptyMap(),
    wait: WaitStrategy = Wait.forListeningPort(),
  ): GenericContainer<*> =
    GenericContainer<Nothing>(image).apply {
      withNetwork(network)
      withNetworkAliases(alias)
      withExposedPorts(*exposedPorts.toTypedArray())
      hostFiles.forEach { (hostPath, dest) -> withCopyFileToContainer(MountableFile.forHostPath(hostPath), dest) }
      env.forEach { (key, value) -> withEnv(key, value) }
      withLogConsumer(logConsumer(alias))
      waitingFor(wait)
    }

  /**
   * An agent container driven by a mounted HOCON config (path topology is config-file-only) plus env-var knobs.
   *
   * @param image the checkout's agent, [agentImage], or a released one, as a completed future of its name.
   * @param waitLogRegex log line the agent prints once it has registered a path (`Registered <url> as /<path> …`).
   */
  fun agentContainer(
    network: Network,
    image: Future<String> = agentImage,
    alias: String = AGENT_ALIAS,
    configResource: String = "containers/agent.conf",
    configText: String? = null,
    env: Map<String, String> = emptyMap(),
    exposedPorts: List<Int> = [],
    classpathFiles: Map<String, String> = emptyMap(),
    hostFiles: Map<String, String> = emptyMap(),
    waitLogRegex: String = ".*Registered .* as /.*",
    waitTimes: Int = 1,
    wait: WaitStrategy? = null,
  ): GenericContainer<*> =
    GenericContainer<Nothing>(image).apply {
      withNetwork(network)
      withNetworkAliases(alias)
      withEnv("AGENT_CONFIG", "/config/agent.conf")
      withConfig(configText, configResource, "/config/agent.conf")
      classpathFiles.forEach { (resource, dest) -> withClasspathResourceMapping(resource, dest, BindMode.READ_ONLY) }
      hostFiles.forEach { (hostPath, dest) -> withCopyFileToContainer(MountableFile.forHostPath(hostPath), dest) }
      env.forEach { (key, value) -> withEnv(key, value) }
      if (exposedPorts.isNotEmpty()) withExposedPorts(*exposedPorts.toIntArray().toTypedArray())
      withLogConsumer(logConsumer(alias))
      waitingFor(wait ?: Wait.forLogMessage(waitLogRegex, waitTimes))
    }

  /** @param ymlText the config itself, for one a spec makes, in place of [ymlResource]. */
  fun prometheusContainer(
    network: Network,
    ymlResource: String = "containers/prometheus.yml",
    ymlText: String? = null,
  ): GenericContainer<*> =
    GenericContainer<Nothing>(PROMETHEUS_IMAGE).apply {
      withNetwork(network)
      withNetworkAliases(PROMETHEUS_ALIAS)
      withConfig(ymlText, ymlResource, PROMETHEUS_YML)
      withExposedPorts(PROMETHEUS_PORT)
      withLogConsumer(logConsumer("prometheus"))
      waitingFor(Wait.forHttp("/-/ready").forPort(PROMETHEUS_PORT))
    }

  // Has the container find at [dest] the config [text], one a spec makes, or with none, the classpath's [resource].
  private fun GenericContainer<*>.withConfig(
    text: String?,
    resource: String,
    dest: String,
  ) {
    if (text != null)
      withCopyToContainer(transferable(text), dest)
    else
      withClasspathResourceMapping(resource, dest, BindMode.READ_ONLY)
  }

  /** A Ktor client that returns non-2xx responses instead of throwing (so 404/503 can be asserted). */
  fun httpClient(): HttpClient = HttpClient(CIO) { expectSuccess = false }

  /**
   * Generate a synthetic Prometheus exposition payload of roughly [seriesCount] series, ending in a
   * recognizable [SENTINEL_METRIC] line. Used to force the agent's chunking + gzip path end-to-end.
   *
   * @return the exposition text and the number of metric (non-comment) lines it contains.
   */
  fun largeMetricsText(seriesCount: Int = LARGE_PAYLOAD_SERIES): Pair<String, Int> {
    val text =
      buildString {
        appendLine("# HELP synthetic_metric Synthetic gauge used to exercise chunked, gzipped scrape responses.")
        appendLine("# TYPE synthetic_metric gauge")
        repeat(seriesCount) { i -> appendLine("synthetic_metric{series=\"$i\"} $i") }
        appendLine("# HELP $SENTINEL_METRIC Final series; proves the whole payload survived chunking.")
        appendLine("# TYPE $SENTINEL_METRIC gauge")
        appendLine("$SENTINEL_METRIC $SENTINEL_VALUE")
      }
    return text to (seriesCount + 1)
  }

  fun transferable(text: String): Transferable = Transferable.of(text)

  const val SENTINEL_METRIC = "sentinel_metric"
  const val SENTINEL_VALUE = 999999
  const val LARGE_PAYLOAD_SERIES = 6000
}

/** Host base URL (`http://<host>:<mappedPort>`) for a container's exposed [port]. */
fun GenericContainer<*>.baseUrl(port: Int): String = "http://$host:${getMappedPort(port)}"

/** HTTP status code for a GET against [url]. */
suspend fun HttpClient.statusOf(url: String): Int = get(url).status.value

/** Response body text for a GET against [url]. */
suspend fun HttpClient.bodyOf(url: String): String = get(url).bodyAsText()

/** What [prometheus] answers the PromQL [query], as JSON, once it has succeeded. */
suspend fun HttpClient.promQuery(
  prometheus: GenericContainer<*>,
  query: String,
): String {
  val body = bodyOf(prometheus.baseUrl(PROMETHEUS_PORT) + "/api/v1/query?query=" + query.encodeURLParameter())
  check(""""status":"success"""" in body) { "Query $query failed: $body" }
  return body
}

/** The proxy's scrape of `/test_metrics`, the path `containers/agent.conf` registers. */
suspend fun HttpClient.scrape(proxy: GenericContainer<*>): String =
  bodyOf(proxy.baseUrl(PROXY_HTTP_PORT) + "/test_metrics")

/** The proxy's own metrics, from its metrics port, which `METRICS_ENABLED` turns on. */
suspend fun HttpClient.proxyMetrics(proxy: GenericContainer<*>): String =
  bodyOf(proxy.baseUrl(PROXY_METRICS_PORT) + "/metrics")

/**
 * Checks, once a second for [duration], that [proxy]'s one agent stays on its first connection, with no stream ended,
 * and what [alsoCheck] checks of the proxy's metrics. Once a second, not `continually`'s every 25 ms, which fetched and
 * rendered the proxy's whole metrics page hundreds of times while other specs' containers shared the machine.
 */
suspend fun HttpClient.shouldKeepFirstConnection(
  proxy: GenericContainer<*>,
  duration: Duration,
  alsoCheck: (metrics: String) -> Unit = {},
) {
  continually(
    continuallyConfig<Unit> {
      this.duration = duration
      interval = 1.seconds
    },
  ) {
    val metrics = proxyMetrics(proxy)
    metrics.sampleValue(ContainerTestSupport.PROXY_CONNECTS) shouldBe 1.0
    metrics.sampleValue(ContainerTestSupport.PROXY_STREAMS_ENDED) shouldBe 0.0
    alsoCheck(metrics)
  }
}

/**
 * A sample's value in this exposition text, by its name and labels as written (`name{label="value"}`). A missing sample
 * fails, as the counters the specs read start at zero.
 */
fun String.sampleValue(sample: String): Double =
  checkNotNull(lineSequence().firstOrNull { it.startsWith("$sample ") }) { "No $sample in the metrics" }
    .substringAfter(' ')
    .trim()
    .toDouble()

/** Best-effort stop of every supplied container, swallowing teardown failures. */
fun stopQuietly(vararg containers: GenericContainer<*>) {
  containers.forEach { container ->
    try {
      container.stop()
    } catch (_: Exception) {
      // best-effort teardown
    }
  }
}

/** Best-effort close of a Testcontainers [Network], swallowing teardown failures. */
fun closeQuietly(network: Network) {
  try {
    network.close()
  } catch (_: Exception) {
    // best-effort teardown
  }
}

/**
 * Starts [containers], in order, from the `beforeSpec` of a spec whose tests share them, and runs [teardown], which the
 * spec's `afterSpec` runs too, before passing on the failure of one that doesn't start. Kotest skips `afterSpec` once
 * `beforeSpec` throws, so the containers already started, the spec's network, and its HTTP client outlived the spec,
 * and, with three container specs running at once in one JVM, the rest of the run.
 */
fun startOrTearDown(
  vararg containers: GenericContainer<*>,
  teardown: () -> Unit,
) {
  try {
    containers.forEach { it.start() }
  } catch (e: Throwable) {
    teardown()
    throw e
  }
}
