/**
 * The Spring Boot starter for prometheus-proxy's embedded agent: with it on the classpath and
 * {@code prometheus-proxy.agent.proxy} set, a Spring Boot app runs an agent that serves the app's metrics registry to
 * Prometheus through the proxy, in-process, and reports its connection in Actuator's health.
 */
package io.prometheus.agent.spring;
