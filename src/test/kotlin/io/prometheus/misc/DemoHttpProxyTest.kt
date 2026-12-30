@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import com.charleskorn.kaml.YamlMap
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.prometheus.evals.resolved
import io.prometheus.evals.resolvedEntries
import io.prometheus.evals.scalarContent
import io.prometheus.evals.yamlDocuments
import java.io.File

// Docker gives every container the HTTP proxy its own config names (~/.docker/config.json's proxies), and that one
// can't resolve a compose service's name. The agents, Grafana, Caddy, and the health checks each follow it by rules of
// their own, so there a demo's containers never turned healthy, or its agents never connected.
class DemoHttpProxyTest : StringSpec() {
  init {
    // Those rules differ in which case they read first, and in whether they read NO_PROXY at all.
    "the demos' shared env file should blank an HTTP proxy's variables, in either case" {
      NO_HTTP_PROXY.readLines().filterNot { it.startsWith("#") } shouldContainExactlyInAnyOrder
        ["HTTP_PROXY=", "http_proxy=", "HTTPS_PROXY=", "https_proxy="]
    }

    // Compose has a service's environment win over the file, so the Go demo's agents keep the HTTP proxy they name.
    "every service of every demo should start from it" {
      val composeFiles = File("demos").listFiles().orEmpty().map { File(it, "docker/compose.yml") }.filter { it.isFile }
      composeFiles.shouldNotBeEmpty()
      assertSoftly {
        for (compose in composeFiles.sorted()) {
          withClue(compose.path) {
            services(compose).filterValues { !blanksHttpProxy(compose, it) }.keys.shouldBeEmpty()
          }
        }
      }
    }

    // The Go demo's config replaces the image's. With no limit set, Squid sizes a table by the container's, which
    // Debian's Docker packages leave at a billion, and dies; and Docker's networks can have any address its config
    // names, not only a private range's (December 27 #13).
    "the Go demo's Squid should set its file limit, and take a client from any address" {
      val config = File("demos/go/squid/squid.conf").readLines()
      config shouldContain "max_filedescriptors 1024"
      config.filter { it.startsWith("http_access") } shouldContainExactly
        ["http_access deny tunnel !tls_port", "http_access allow all"]
    }
  }

  private fun services(compose: File): Map<String, YamlMap> {
    val root = yamlDocuments(compose.readText()).single() as YamlMap
    return (root.resolved("services") as YamlMap).resolvedEntries().mapValues { (_, service) -> service as YamlMap }
  }

  private fun blanksHttpProxy(
    compose: File,
    service: YamlMap,
  ): Boolean {
    val envFile = service.resolved("env_file")?.scalarContent() ?: return false
    return File(compose.parentFile, envFile).canonicalFile == NO_HTTP_PROXY.canonicalFile
  }

  companion object {
    private val NO_HTTP_PROXY = File("demos/no-http-proxy.env")
  }
}
