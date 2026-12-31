package consumercheck;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.prometheus.agent.EmbeddedAgentConfig;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.Request;

/** Uses each library of the pom's beside the agent, then starts the agent, and fails when one doesn't work. */
public class OlderLibraries {
  public static void main(String[] args) {
    // Micrometer's registry, scraped as the app's own /metrics route scrapes it
    var registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    registry.counter("orders", "size", "large").increment(3);
    require(registry.scrape().contains("orders_total{size=\"large\"} 3.0"), "Micrometer's scrape lacks orders_total");

    // A tag's class goes through kotlin-reflect, which OkHttp doesn't bring, once the agent does
    var request = new Request.Builder().url("http://localhost/orders").tag(String.class, "large").build();
    require("large".equals(request.tag(String.class)), "OkHttp's request lost its tag");

    // No proxy answers there, so the agent starts and goes on trying to connect
    var refusal = new AtomicReference<String>();
    var agent =
        EmbeddedAgentConfig.builder()
            .proxy("localhost:1")
            .source("order_metrics", registry.getPrometheusRegistry())
            .build()
            .startIfConfigured(false, (reason, e) -> refusal.set(reason));
    require(agent != null, "the agent didn't start: " + refusal.get());
    agent.shutdown();
  }

  private static void require(boolean holds, String problem) {
    if (!holds) {
      throw new IllegalStateException(problem);
    }
  }
}
