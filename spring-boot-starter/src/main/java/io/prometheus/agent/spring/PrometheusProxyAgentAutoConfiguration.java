package io.prometheus.agent.spring;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;

/**
 * Runs an embedded agent with the app, as {@link PrometheusProxyAgent}, unless {@code prometheus-proxy.agent.enabled}
 * is false. An app's own {@code PrometheusProxyAgent} bean takes the place of the starter's.
 * {@link PrometheusProxyAgentHealthAutoConfiguration} reports its connection.
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "prometheus-proxy.agent", name = "enabled", matchIfMissing = true)
@EnableConfigurationProperties(PrometheusProxyAgentProperties.class)
public final class PrometheusProxyAgentAutoConfiguration {
  @Bean
  @ConditionalOnMissingBean
  PrometheusProxyAgent prometheusProxyAgent(PrometheusProxyAgentProperties properties, ApplicationContext context) {
    return new PrometheusProxyAgent(properties, context);
  }
}
