package io.prometheus.agent;

import io.prometheus.metrics.model.registry.PrometheusRegistry;

// MetricsSource.of as Java calls it: a static method of the interface, which Kotlin reaches through its Companion
// instead, so only a Java caller runs it. RegistryMetricsSourceTest calls it.
final class RegistrySourceFromJava {
  private RegistrySourceFromJava() {}

  static MetricsSource of(PrometheusRegistry registry) {
    return MetricsSource.of(registry);
  }
}
