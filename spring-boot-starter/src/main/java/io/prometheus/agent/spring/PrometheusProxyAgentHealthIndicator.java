package io.prometheus.agent.spring;

import io.prometheus.agent.EmbeddedAgentInfo;
import java.util.Objects;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

/**
 * The agent's connection, as Actuator's {@code prometheusAgent} health component: UP, with the agent's name and the
 * proxy it reached, while it's connected, and UNKNOWN while it's off or reconnecting, never DOWN, so a proxy that's
 * away doesn't take the app out of a load balancer or have it restarted. An agent that has stopped for good, as a JVM
 * {@code Error} such as an {@code OutOfMemoryError} stops it, is UNKNOWN too, but with {@code proxy} {@code stopped},
 * not {@code reconnecting}, since it won't connect again until the app restarts, and, when it failed, the failure's
 * class as {@code failure}.
 */
public class PrometheusProxyAgentHealthIndicator implements HealthIndicator {
  private final PrometheusProxyAgent agent;

  /**
   * The health of {@code agent}'s connection.
   *
   * @param agent the agent
   */
  public PrometheusProxyAgentHealthIndicator(PrometheusProxyAgent agent) {
    this.agent = agent;
  }

  @Override
  public Health health() {
    return agent.agent()
        .map(PrometheusProxyAgentHealthIndicator::health)
        .orElseGet(() -> Health.unknown().withDetail("agent", "off").build());
  }

  private static Health health(EmbeddedAgentInfo info) {
    if (info.isConnected()) {
      return Health.up()
          .withDetail("agent", info.getAgentName())
          // Read apart from isConnected, so a connection that dropped in between has no endpoint
          .withDetail("proxy", Objects.requireNonNullElse(info.getProxyEndpoint(), "reconnecting"))
          .build();
    }
    // Not connected, but running, so it reconnects; or stopped or failed, for good, which isConnected alone can't tell
    // from a reconnect (December 16 review, #40)
    if (info.isRunning()) {
      return Health.unknown().withDetail("agent", info.getAgentName()).withDetail("proxy", "reconnecting").build();
    }
    Health.Builder stopped = Health.unknown().withDetail("agent", info.getAgentName()).withDetail("proxy", "stopped");
    Throwable failure = info.getFailure();
    if (failure != null) {
      stopped.withDetail("failure", failure.getClass().getName());
    }
    return stopped.build();
  }
}
