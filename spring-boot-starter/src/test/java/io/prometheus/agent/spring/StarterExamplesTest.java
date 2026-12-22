package io.prometheus.agent.spring;

import static org.assertj.core.api.Assertions.assertThat;

import io.prometheus.metrics.model.registry.PrometheusRegistry;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.endpoint.SanitizableData;
import org.springframework.boot.actuate.endpoint.SanitizingFunction;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import website.ActuatorSanitizing;
import website.AgentCustomizations;
import website.Alerts;
import website.BatchJobs;
import website.SecretStore;

// The docs site's Spring Boot Starter page shows website/application.yml and website.AgentCustomizations: they do
// what the page says.
// Each test asserts inside the context runner's lambda, the Spring Boot idiom, where PMD's rule doesn't look
@SuppressWarnings("PMD.JUnitTestsShouldIncludeAssert")
class StarterExamplesTest {
  private static final String PEM = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----";
  private static final String PRIVATE_KEY_PEM_SETTING = "prometheus-proxy.agent.settings.tls.privateKeyPem";
  private static final String HTTP_PROXY_SETTING = "prometheus-proxy.agent.settings.proxy.httpProxy";
  private static final String VALUE = "value";

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(PrometheusProxyAgentAutoConfigurationTest.STARTER)
          .withBean(PrometheusRegistry.class, PrometheusRegistry::new);

  @Test
  void thePagesYamlReadsTheAgentsSettingsFromTheEnvironment() throws IOException {
    PropertySource<?> yaml =
        new YamlPropertySourceLoader().load("page", new ClassPathResource("website/application.yml")).get(0);
    int closedPort = freePort();
    runner
        .withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(yaml))
        // As the environment gives them; the placeholders read system properties too
        .withSystemProperties("PROMETHEUS_PROXY=localhost:" + closedPort, "PROMETHEUS_AGENT_TOKEN=s3cret")
        .run(context -> {
          assertThat(context.getBean(PrometheusProxyAgent.class).isRunning()).isTrue();
          assertThat(context.getBean(PrometheusProxyAgent.class).config().toString())
              .contains(
                  "proxy={endpoints=[localhost:" + closedPort + "]}",
                  "agentToken=(set)",
                  "name=roastery",
                  "sources={roastery_metrics=in-process}",
                  "stopTimeout=8s")
              // No PROMETHEUS_PROXY_CERT, so no TLS
              .doesNotContain("tls=");
        });
  }

  // With PROMETHEUS_PROXY_CERT, the page's YAML checks the proxy's certificate against the name fromEnvironment()
  // does: PROMETHEUS_PROXY_AUTHORITY, or without it prometheus-proxy, the name Cloud Platforms issues it to, rather than
  // the host the agent dials
  @Test
  void thePagesYamlChecksTheCertificateAgainstTheNameFromEnvironmentDoes() throws IOException {
    PropertySource<?> yaml =
        new YamlPropertySourceLoader().load("page", new ClassPathResource("website/application.yml")).get(0);
    ApplicationContextRunner withYaml =
        runner.withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(yaml));
    String proxy = "PROMETHEUS_PROXY=localhost:" + freePort();
    String cert = "PROMETHEUS_PROXY_CERT=" + PEM;

    withYaml
        .withSystemProperties(proxy, cert)
        .run(context -> assertThat(context.getBean(PrometheusProxyAgent.class).config().toString())
            .contains("tls={overrideAuthority=prometheus-proxy, trustCertCollectionPem=(set)}"));
    withYaml
        .withSystemProperties(proxy, cert, "PROMETHEUS_PROXY_AUTHORITY=proxy.example.com")
        .run(context -> assertThat(context.getBean(PrometheusProxyAgent.class).config().toString())
            .contains("tls={overrideAuthority=proxy.example.com, trustCertCollectionPem=(set)}"));
  }

  @Test
  void thePagesCustomizerSetsTheCertificateAndServesASecondRegistry() {
    runner
        .withUserConfiguration(AgentCustomizations.class)
        .withBean(SecretStore.class, () -> name -> PEM)
        .withBean(BatchJobs.class, () -> PrometheusRegistry::new)
        .withBean(Alerts.class, () -> message -> { })
        .run(context ->
            assertThat(context.getBean(PrometheusProxyAgent.class).config().toString())
                .contains(
                    "tls={overrideAuthority=prometheus-proxy, trustCertCollectionPem=(set)}",
                    "batch_jobs_metrics=in-process",
                    "application_metrics=in-process"));
  }

  // PEM is a certificate's shape, not a certificate, so the agent can't start with it
  @Test
  void thePagesCustomizerAlertsWhyTheAgentCouldNotStart() throws IOException {
    List<String> alerts = new CopyOnWriteArrayList<>();
    runner
        .withPropertyValues("prometheus-proxy.agent.proxy=localhost:" + freePort())
        .withUserConfiguration(AgentCustomizations.class)
        .withBean(SecretStore.class, () -> name -> PEM)
        .withBean(BatchJobs.class, () -> PrometheusRegistry::new)
        .withBean(Alerts.class, () -> alerts::add)
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(PrometheusProxyAgent.class).isRunning()).isFalse();
          assertThat(alerts).singleElement().asString().startsWith("No metrics from this app: ");
        });
  }

  // The page's sanitizer masks the agent's secrets, those Spring Boot's likely-sensitive keys miss among them, and
  // leaves its other settings as they are
  @Test
  void thePagesSanitizerMasksTheAgentsSecrets() {
    new ApplicationContextRunner()
        .withUserConfiguration(ActuatorSanitizing.class)
        .run(context -> {
          SanitizingFunction sanitizer = context.getBean(SanitizingFunction.class);
          assertThat(List.of(
                  "prometheus-proxy.agent.token",
                  "prometheus-proxy.agent.client-key",
                  "prometheus-proxy.agent.dashboard.password",
                  "prometheus-proxy.agent.paths[0].password",
                  PRIVATE_KEY_PEM_SETTING,
                  "PRIVATE_KEY_PEM",
                  HTTP_PROXY_SETTING,
                  "HTTPS_PROXY",
                  "https_proxy"))
              .allSatisfy(key -> assertThat(sanitized(sanitizer, key)).isEqualTo(SanitizableData.SANITIZED_VALUE));
          assertThat(List.of("prometheus-proxy.agent.proxy", "prometheus-proxy.agent.name"))
              .allSatisfy(key -> assertThat(sanitized(sanitizer, key)).isEqualTo(VALUE));
        });
  }

  // Why the page's sanitizer adds the PEM and HTTP proxy keys: Spring Boot's likely-sensitive keys leave them out
  @Test
  void springBootsLikelySensitiveKeysMissThePemAndHttpProxyKeys() {
    SanitizingFunction likelySensitive = SanitizingFunction.sanitizeValue().ifLikelySensitive();
    assertThat(List.of(PRIVATE_KEY_PEM_SETTING, "PRIVATE_KEY_PEM", HTTP_PROXY_SETTING, "HTTPS_PROXY"))
        .allSatisfy(key -> assertThat(sanitized(likelySensitive, key)).isEqualTo(VALUE));
  }

  private static Object sanitized(SanitizingFunction function, String key) {
    return function.applyUnlessFiltered(new SanitizableData(null, key, VALUE)).getValue();
  }

  private static int freePort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }
}
