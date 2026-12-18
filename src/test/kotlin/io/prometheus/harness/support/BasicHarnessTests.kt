package io.prometheus.harness.support

import com.pambrose.common.dsl.KtorDsl
import com.pambrose.common.dsl.KtorDsl.get
import com.pambrose.common.dsl.KtorDsl.withHttpClient
import com.pambrose.common.dsl.blockingGet
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.prometheus.agent.AgentPathManager
import io.prometheus.common.TestCerts.TEST_CERTS_NOT_AFTER
import io.prometheus.common.TestPorts.HARNESS_REFUSED_TARGET_PORT
import io.prometheus.harness.HarnessConstants.HARNESS_CONFIG
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

internal object BasicHarnessTests {
  private val logger = logger {}

  fun missingPathTest(
    proxyPort: Int,
    caller: String,
  ) {
    logger.debug { "Calling missingPathTest() from $caller" }
    KtorDsl.blockingGet("$proxyPort/".withPrefix()) { response ->
      response.status shouldBe HttpStatusCode.NotFound
    }
  }

  fun invalidPathTest(
    proxyPort: Int,
    caller: String,
  ) {
    logger.debug { "Calling invalidPathTest() from $caller" }
    KtorDsl.blockingGet("$proxyPort/invalid_path".withPrefix()) { response ->
      response.status shouldBe HttpStatusCode.NotFound
    }
  }

  suspend fun addRemovePathsTest(
    pathManager: AgentPathManager,
    proxyPort: Int,
    caller: String,
  ) {
    logger.debug { "Calling addRemovePathsTest() from $caller" }

    // Take into account pre-existing paths already registered
    val originalSize = pathManager.pathMapSize()

    var cnt = 0
    repeat(HARNESS_CONFIG.addRemoveReps) { i ->
      val path = "test-$i"
      pathManager.let { manager ->
        manager.registerPath(path, "$proxyPort/$path".withPrefix())
        cnt++
        manager.pathMapSize() shouldBe originalSize + cnt
        manager.unregisterPath(path)
        cnt--
        manager.pathMapSize() shouldBe originalSize + cnt
      }
    }
  }

  suspend fun invalidAgentUrlTest(
    pathManager: AgentPathManager,
    proxyPort: Int,
    caller: String,
    badPath: String = "badPath",
  ) {
    logger.debug { "Calling invalidAgentUrlTest() from $caller" }

    // A port nothing listens on, so the agent's scrape is refused.
    pathManager.registerPath(badPath, "$HARNESS_REFUSED_TARGET_PORT/metrics".withPrefix())
    // Unregistered however the scrape ends, so a failed assertion doesn't leave the path for the cases after it.
    TestUtils.withTeardown({ pathManager.unregisterPath(badPath) }) {
      KtorDsl.blockingGet("$proxyPort/$badPath".withPrefix()) { response ->
        // Invalid agent URL causes IOException, which should return ServiceUnavailable (503)
        response.status shouldBe HttpStatusCode.ServiceUnavailable
      }
    }
  }

  suspend fun threadedAddRemovePathsTest(
    pathManager: AgentPathManager,
    proxyPort: Int,
    caller: String,
  ) {
    logger.debug { "Calling threadedAddRemovePathsTest() from $caller" }
    val paths: MutableList<String> = []

    // Take into account pre-existing paths already registered
    val originalSize = pathManager.pathMapSize()

    withTimeoutOrNull(30.seconds) {
      val mutex = Mutex()
      val jobs =
        List(HARNESS_CONFIG.addRemoveReps) { i ->
          launch(Dispatchers.IO) {
            val path = "test-$i"
            val url = "$proxyPort/$path".withPrefix()
            mutex.withLock { paths += path }
            pathManager.registerPath(path, url)
          }
        }

      jobs.forEach { job ->
        job.join()
        job.getCancellationException().cause.shouldBeNull()
      }
    }.shouldNotBeNull()

    paths.size shouldBe HARNESS_CONFIG.addRemoveReps
    pathManager.pathMapSize() shouldBe (originalSize + HARNESS_CONFIG.addRemoveReps)

    withTimeoutOrNull(30.seconds) {
      val jobs =
        List(paths.size) {
          launch(Dispatchers.IO) {
            pathManager.unregisterPath(paths[it])
          }
        }

      jobs.forEach { job ->
        job.join()
        job.getCancellationException().cause.shouldBeNull()
      }
    }.shouldNotBeNull()

    pathManager.pathMapSize() shouldBe originalSize
  }

  /**
   * Checks that the metrics port [metricsPort] serves a TLS certificate expiry series for each of [expected], by the
   * family's name and the series' `material`, at the test certificates' NotAfter, and no other. The proxy and agent of
   * a harness spec share the JVM's default registry, so either one's port serves both's series.
   */
  suspend fun tlsExpiryTest(
    metricsPort: Int,
    expected: Set<Pair<String, String>>,
    caller: String,
  ) {
    logger.debug { "Calling tlsExpiryTest() from $caller" }
    withHttpClient {
      get("$metricsPort/metrics".withPrefix()) { response ->
        response.status shouldBe HttpStatusCode.OK
        val served =
          TLS_EXPIRY_LINE.findAll(response.bodyAsText()).associate { match ->
            val (name, material, value) = match.destructured
            (name to material) to value.toDouble()
          }
        served shouldBe expected.associateWith { TEST_CERTS_NOT_AFTER.epochSeconds.toDouble() }
      }
    }
  }

  // A TLS certificate expiry series in the text format: its family's name, its material, and its value.
  private val TLS_EXPIRY_LINE =
    Regex(
      """^((?:proxy|agent)_tls_cert_expiry_timestamp_seconds)\{[^}]*material="(\w+)"[^}]*} (\S+)$""",
      RegexOption.MULTILINE,
    )
}
