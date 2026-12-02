package website;

import io.prometheus.metrics.model.registry.PrometheusRegistry;

/** An app's batch jobs, with a metrics registry of their own, for {@link AgentCustomizations}. */
public interface BatchJobs {
  /**
   * The jobs' registry, which isn't the app's.
   *
   * @return the registry
   */
  PrometheusRegistry registry();
}
