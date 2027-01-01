@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.containers

import com.github.dockerjava.api.model.ContainerNetwork
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.string.shouldContain
import io.prometheus.containers.support.ContainerTestSupport.METRICS_STUB_ALIAS
import io.prometheus.containers.support.ContainerTestSupport.NGINX_METRICS_DEST
import io.prometheus.containers.support.ContainerTestSupport.agentContainer
import io.prometheus.containers.support.ContainerTestSupport.containerTestsEnabled
import io.prometheus.containers.support.ContainerTestSupport.httpClient
import io.prometheus.containers.support.ContainerTestSupport.metricsStub
import io.prometheus.containers.support.ContainerTestSupport.proxyContainer
import io.prometheus.containers.support.ContainerTestSupport.transferable
import io.prometheus.containers.support.closeQuietly
import io.prometheus.containers.support.scrape
import io.prometheus.containers.support.startOrTearDown
import io.prometheus.containers.support.stopQuietly
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.Network
import kotlin.time.Duration.Companion.seconds

// Apps redeployed together on a Docker network can trade addresses, and the JVM remembers one for 30 seconds, so the
// agent's image scraped one app as another for that long.
class ContainersMovedTargetTest : StringSpec() {
  init {
    if (!containerTestsEnabled()) {
      "the agent follows a target's name to its new address (set RUN_CONTAINER_TESTS=true to enable)"
        .config(enabled = false) { }
    } else {
      "the agent follows a target's name to its new address within seconds" {
        val network = Network.newNetwork()
        val target = metricsStub(network)
        val next = metricsStub(network, alias = "next", files = emptyMap(), waitPath = "/")
        next.withCopyToContainer(transferable("metric_moved 1\n"), NGINX_METRICS_DEST)
        val proxy = proxyContainer(network)
        val agent = agentContainer(network)
        val httpClient = httpClient()
        val teardown = {
          httpClient.close()
          stopQuietly(agent, proxy, next, target)
          closeQuietly(network)
        }
        startOrTearDown(target, next, proxy, agent, teardown = teardown)
        try {
          eventually(30.seconds) { httpClient.scrape(proxy) shouldContain "metric_under_test 42" }

          // The name goes to a container that has another address, as the target still holds its own
          val docker = DockerClientFactory.instance().client()
          val leave = docker.disconnectFromNetworkCmd().withNetworkId(network.id)
          leave.withContainerId(next.containerId).exec()
          docker
            .connectToNetworkCmd()
            .withNetworkId(network.id)
            .withContainerId(next.containerId)
            .withContainerNetwork(ContainerNetwork().withAliases(METRICS_STUB_ALIAS))
            .exec()
          leave.withContainerId(target.containerId).exec()

          // Half the JVM's 30 seconds, which began with the scrape above
          eventually(15.seconds) { httpClient.scrape(proxy) shouldContain "metric_moved 1" }
        } finally {
          teardown()
        }
      }
    }
  }
}
