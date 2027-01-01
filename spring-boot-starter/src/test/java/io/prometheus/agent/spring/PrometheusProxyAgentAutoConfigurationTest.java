package io.prometheus.agent.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.core.env.StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.prometheus.agent.EmbeddedAgentInfo;
import io.prometheus.common.ConfigLoadException;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ByteArrayResource;

// Each test asserts inside the context runner's lambda, the Spring Boot idiom, where PMD's rule doesn't look
@SuppressWarnings("PMD.JUnitTestsShouldIncludeAssert")
class PrometheusProxyAgentAutoConfigurationTest {
  private static final String PEM = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----";

  // The starter's auto-configurations, as its AutoConfiguration.imports lists them
  static final AutoConfigurations STARTER =
      AutoConfigurations.of(PrometheusProxyAgentAutoConfiguration.class, PrometheusProxyAgentHealthAutoConfiguration.class);

  // The app's registry, as Spring Boot's Prometheus export makes it a bean
  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(STARTER)
          .withBean(PrometheusRegistry.class, PrometheusRegistry::new)
          .withPropertyValues("spring.application.name=orders");

  @Test
  void withoutAProxyTheAgentStaysOff() {
    runner.run(context -> {
      PrometheusProxyAgent agent = context.getBean(PrometheusProxyAgent.class);
      assertThat(agent.isRunning()).isFalse();
      assertThat(agent.agent()).isEmpty();
    });
  }

  @Test
  void turnedOffThereIsNoAgent() {
    runner
        .withPropertyValues("prometheus-proxy.agent.enabled=false", "prometheus-proxy.agent.proxy=localhost:50051")
        .run(context -> assertThat(context).doesNotHaveBean(PrometheusProxyAgent.class));
  }

  // Closing the context stops the agent itself, through its handle, not only the bean's own record of it: an embedded
  // agent has no shutdown hook, so one the bean let go of would run on, reconnecting, for as long as the JVM did
  @Test
  void withAProxyTheAgentStartsAndStopsWithTheApp() throws IOException {
    int closedPort = freePort();
    PrometheusProxyAgent[] started = new PrometheusProxyAgent[1];
    EmbeddedAgentInfo[] handle = new EmbeddedAgentInfo[1];
    runner
        .withPropertyValues("prometheus-proxy.agent.proxy=localhost:" + closedPort)
        .run(context -> {
          assertThat(context).hasNotFailed();
          started[0] = context.getBean(PrometheusProxyAgent.class);
          assertThat(started[0].isRunning()).isTrue();
          handle[0] = started[0].agent().orElseThrow();
          assertThat(handle[0].getAgentName()).isEqualTo("orders");
          assertThat(handle[0].isRunning()).isTrue();
        });
    assertThat(started[0].isRunning()).isFalse();
    assertThat(started[0].agent()).isEmpty();
    assertThat(handle[0].isRunning()).isFalse();
  }

  // The last phase, so the agent starts once the app is up, and stops first, before a graceful shutdown stops the web
  // server, which Spring Boot does in a phase below it
  @Test
  void theAgentStartsInTheLastPhaseAndStopsInTheFirst() {
    PrometheusProxyAgent agent =
        new PrometheusProxyAgent(new PrometheusProxyAgentProperties(), mock(ApplicationContext.class));

    assertThat(agent.getPhase()).isEqualTo(SmartLifecycle.DEFAULT_PHASE);
    assertThat(agent.isAutoStartup()).isTrue();
  }

  @Test
  void thePropertiesBecomeTheAgentsSettings() {
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.name=orders-east",
            "prometheus-proxy.agent.token=s3cret",
            "prometheus-proxy.agent.tls=true",
            "prometheus-proxy.agent.trust-certificate=" + PEM,
            "prometheus-proxy.agent.authority=prometheus-proxy",
            "prometheus-proxy.agent.client-certificate=" + PEM,
            "prometheus-proxy.agent.client-key=" + PEM,
            "prometheus-proxy.agent.consolidated=true",
            "prometheus-proxy.agent.metrics-port=9101",
            "prometheus-proxy.agent.metrics-proxy-path=/orders_agent_metrics",
            "prometheus-proxy.agent.metrics-proxy-path-labels.team=coffee",
            "prometheus-proxy.agent.dashboard.port=9102",
            "prometheus-proxy.agent.dashboard.host=127.0.0.1",
            "prometheus-proxy.agent.dashboard.username=ops",
            "prometheus-proxy.agent.dashboard.password=hunter2",
            "prometheus-proxy.agent.paths[0].path=grinder_metrics",
            "prometheus-proxy.agent.paths[0].url=http://grinder:9100/metrics",
            "prometheus-proxy.agent.paths[0].username=scraper",
            "prometheus-proxy.agent.paths[0].password=p@ss",
            "prometheus-proxy.agent.paths[0].labels.team=coffee")
        .run(context -> {
          String settings = config(context);
          assertThat(settings)
              .contains(
                  "name=orders-east",
                  "agentToken=(set)",
                  "tls={certChainPem=(set), enabled=true, overrideAuthority=prometheus-proxy, privateKeyPem=(set), "
                      + "trustCertCollectionPem=(set)}",
                  "consolidated=true",
                  "metrics={enabled=true, port=9101, proxyPath=orders_agent_metrics, "
                      + "proxyPathLabels={\"team\":\"coffee\"}}",
                  "dashboard={enabled=true, host=127.0.0.1, password=(set), port=9102, username=ops}",
                  "labels={\"team\":\"coffee\"}, name=grinder_metrics, path=grinder_metrics, url=http://",
                  "grinder:9100/metrics",
                  "sources={orders_metrics=in-process}")
              .doesNotContain("s3cret", "hunter2", "p@ss", "MIIB");
        });
  }

  @Test
  void theLoggedPropertiesLeaveOutALoginInTheProxysAddress() {
    runner
        .withPropertyValues("prometheus-proxy.agent.proxy=proxy-a:443,bob:hunter2,x@proxy-b:443")
        .run(context -> assertThat(context.getBean(PrometheusProxyAgentProperties.class).toString())
            .contains("proxy=proxy-a:443,***,***@proxy-b:443, ")
            .doesNotContain("hunter2"));
  }

  // The properties' toString, there so they can be logged, masks a target URL as the agent's logs do: its user info, up
  // to the last @ before the host, and each query value, keeping the keys
  @Test
  void theLoggedPropertiesMaskATargetUrlsCredentialsAndQueryValues() {
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.paths[0].path=grinder_metrics",
            "prometheus-proxy.agent.paths[0].url=https://u:pw@grinder:9100/metrics?api_key=k3y&x=1#top")
        .run(context -> assertThat(context.getBean(PrometheusProxyAgentProperties.class).toString())
            .contains("url=https://***@grinder:9100/metrics?api_key=***&x=***#top")
            .doesNotContain("pw", "k3y", "x=1"));

    assertThat(PrometheusProxyAgentProperties.shownUrl("http://grinder:9100/metrics")).isEqualTo(
        "http://grinder:9100/metrics");
    assertThat(PrometheusProxyAgentProperties.shownUrl("http://a@b@grinder/m?flag&k=v&")).isEqualTo(
        "http://***@grinder/m?flag&k=***&");
    assertThat(PrometheusProxyAgentProperties.shownUrl(null)).isNull();
  }

  // A user name that's an email address, or a password with an @ in it, is masked whole: stopping at the first @, as
  // the mask once did, showed the rest of it. An @ after the host, in the path, is left alone.
  @Test
  void aTargetUrlsUserInfoIsMaskedUpToTheLastAtBeforeTheHost() {
    assertThat(PrometheusProxyAgentProperties.shownUrl("https://alice@corp.com:s3cr3t@grinder/metrics")).isEqualTo(
        "https://***@grinder/metrics");
    assertThat(PrometheusProxyAgentProperties.shownUrl("https://admin:p@ssword@grinder:9100/metrics")).isEqualTo(
        "https://***@grinder:9100/metrics");
    assertThat(PrometheusProxyAgentProperties.shownUrl("https://grinder/@alice")).isEqualTo("https://grinder/@alice");
    assertThat(PrometheusProxyAgentProperties.shownUrl("https://u:pw@grinder/@alice")).isEqualTo(
        "https://***@grinder/@alice");
    assertThat(PrometheusProxyAgentProperties.shownUrl("https://grinder\\@alice")).isEqualTo(
        "https://grinder\\@alice");
  }

  // The agent's own rule, so what its logs mask, the properties do
  @Test
  void aTargetUrlsLoginIsMaskedWithASlashInItOrWithoutAScheme() {
    assertThat(PrometheusProxyAgentProperties.shownUrl("http://ops:Sek/ret2@grinder:9100/metrics")).isEqualTo(
        "http://***@grinder:9100/metrics");
    assertThat(PrometheusProxyAgentProperties.shownUrl("//ops:secret@grinder/metrics")).isEqualTo(
        "//***@grinder/metrics");
  }

  // The starter logs these settings as it starts the agent. Spring Boot's own names have hyphens, where the settings'
  // have none, so a settings key may have one by mistake, or be misspelled
  @Test
  void theSettingsShownLeaveOutASecretUnderASettingsKeyWithHyphensOrOneThatIsntASetting() {
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.proxy=proxy.example.com",
            "prometheus-proxy.agent.settings.agentTokn=s3cret",
            "prometheus-proxy.agent.settings.agent-token=s3cret",
            "prometheus-proxy.agent.settings.client-key=s3cret",
            "prometheus-proxy.agent.settings.proxy.http-proxy=http://user:s3cret@127.0.0.1:9",
            "prometheus-proxy.agent.settings.scrapeTimeoutSecs=5")
        .run(context -> assertThat(config(context))
            .contains(
                "agentTokn=(set)", "agent-token=(set)", "client-key=(set)", "http-proxy=***@127.0.0.1:9",
                "scrapeTimeoutSecs=5")
            .doesNotContain("s3cret"));
  }

  @Test
  void theAppsRegistryIsServedAtTheGivenPath() {
    runner
        .withPropertyValues("prometheus-proxy.agent.path=/roastery_metrics")
        .run(context -> assertThat(config(context)).contains("sources={roastery_metrics=in-process}"));
  }

  @Test
  void theAgentIsNamedForTheAppAndItsBuild() {
    runner
        .withBean(BuildProperties.class, () -> new BuildProperties(version("1.2.3")))
        .run(context -> assertThat(config(context)).contains("name=orders-1.2.3"));
  }

  @Test
  void withoutAnAppNameTheAgentKeepsItsOwnNameAndThePathIsGeneric() {
    new ApplicationContextRunner()
        .withConfiguration(STARTER)
        .withBean(PrometheusRegistry.class, PrometheusRegistry::new)
        .run(context ->
            assertThat(config(context)).doesNotContain("name=").contains("sources={application_metrics=in-process}"));
  }

  // The proxy refuses a path with whitespace, a control character, '?', '#', or a '/' after its leading one, so a
  // default path made from such a name failed the agent's start, blaming source() (November 26 review, #26). Each run
  // of such characters becomes one '_', around the name trimmed.
  @Test
  void anAppNameWithCharactersAPathCantHoldGivesADefaultPathWithout() {
    new ApplicationContextRunner()
        .withConfiguration(STARTER)
        .withBean(PrometheusRegistry.class, PrometheusRegistry::new)
        .withPropertyValues("spring.application.name= Order Service / east?#1 ")
        .run(context ->
            assertThat(config(context))
                .contains("name=Order Service / east?#1", "sources={Order_Service_east_1_metrics=in-process}"));
  }

  // An invisible formatting character, such as U+202E, which shows the text after it reversed, a backslash, and a
  // slash percent-encoded are refused too (December 4 audit, #31).
  @Test
  void anAppNameWithAFormattingCharacterOrBackslashGivesADefaultPathWithout() {
    new ApplicationContextRunner()
        .withConfiguration(STARTER)
        .withBean(PrometheusRegistry.class, PrometheusRegistry::new)
        .withPropertyValues("spring.application.name=Orders\u202e\\east%2Fwest")
        .run(context -> assertThat(config(context)).contains("sources={Orders_east_west_metrics=in-process}"));
  }

  @Test
  void anAgentWhoseAppNameHasSpacesStarts() throws IOException {
    int closedPort = freePort();
    runner
        .withPropertyValues(
            "spring.application.name=Order Service", "prometheus-proxy.agent.proxy=localhost:" + closedPort)
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(PrometheusProxyAgent.class).isRunning()).isTrue();
        });
  }

  // A paths entry is handed to the builder's path(), which refuses a blank path, and now a blank URL too, where the
  // agent dropped the target at startup with a warning, so a required agent's app started without it, and no
  // customizer's onFailure heard of it (November 26 review, #22)
  @Test
  void aPathsEntryWithoutAUrlFailsTheSettings() {
    runner
        .withPropertyValues("prometheus-proxy.agent.paths[0].path=grinder_metrics")
        .run(context ->
            assertThatThrownBy(() -> config(context))
                .isInstanceOf(ConfigLoadException.class)
                .hasMessage("A URL is required for path grinder_metrics"));
  }

  @Test
  void theRegistryIsNotServedWhenTheSourceIsNone() {
    runner
        .withPropertyValues("prometheus-proxy.agent.source=none")
        .run(context -> assertThat(config(context)).doesNotContain("sources="));
  }

  @Test
  void withoutARegistryNothingIsServedInProcess() {
    new ApplicationContextRunner()
        .withConfiguration(STARTER)
        .run(context -> assertThat(config(context)).doesNotContain("sources="));
  }

  // The agent's keys are camel case, which a map's keys keep
  @Test
  void otherSettingsKeepTheirKeys() {
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.settings.scrapeTimeoutSecs=7",
            "prometheus-proxy.agent.settings.http.clientTimeoutSecs=11")
        .run(context -> assertThat(config(context)).contains("scrapeTimeoutSecs=7", "http={clientTimeoutSecs=11}"));
  }

  // Spring Boot reads an empty YAML list as an empty string, which the agent took for no list, so it stayed off. A
  // filter that only denies has to write its metricNameAllow as one, as the Agent Configuration page says
  @Test
  void anEmptyYamlListInTheSettingsIsAnEmptyList() throws IOException {
    String yaml =
        """
        prometheus-proxy.agent:
          proxy: localhost:%d
          settings:
            dashboard:
              allowedHosts: []
            filters:
              - path: orders_metrics
                metricNameAllow: []
                metricNameDeny: ['go_.*']
                allowedQueryParams: []
        """.formatted(freePort());
    PropertySource<?> settings =
        new YamlPropertySourceLoader()
            .load("settings", new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8)))
            .get(0);
    runner
        .withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(settings))
        .run(context -> {
          assertThat(config(context))
              .contains(
                  "dashboard={allowedHosts=[]}",
                  "filters={0={allowedQueryParams=[], metricNameAllow=[], metricNameDeny={0=go_.*}, "
                      + "path=orders_metrics}}");
          assertThat(context.getBean(PrometheusProxyAgent.class).isRunning()).isTrue();
        });
  }

  @Test
  void customizersRunAfterThePropertiesInTheirOrder() {
    runner
        .withPropertyValues("prometheus-proxy.agent.name=from-properties")
        .withUserConfiguration(Customizers.class)
        .run(context -> assertThat(config(context)).contains("name=second", "scrapeTimeoutSecs=9"));
  }

  // As the customizer's Javadoc and the page say: a builder method doesn't replace a settings.<key> property, which is
  // a setting(), but the customizer's own setting() does
  @Test
  void aCustomizerChangesASettingsPropertyWithSettingNotABuilderMethod() {
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.settings.name=from-settings",
            "prometheus-proxy.agent.settings.scrapeTimeoutSecs=7")
        .withBean(PrometheusProxyAgentCustomizer.class, () -> builder ->
            builder.name("from-the-customizer").setting("scrapeTimeoutSecs", 9))
        .run(context ->
            assertThat(config(context))
                .contains("name=from-settings", "scrapeTimeoutSecs=9")
                .doesNotContain("from-the-customizer", "scrapeTimeoutSecs=7"));
  }

  @Test
  void aRequiredAgentWithoutAProxyFailsTheApp() {
    runner
        .withPropertyValues("prometheus-proxy.agent.required=true")
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessage("No proxy is set (prometheus-proxy.agent.proxy or PROXY_HOSTNAME), and "
                    + "prometheus-proxy.agent.required is true"));
  }

  // The agent's own rule, EmbeddedAgentConfig.namesProxy(), read once the customizers have run: the starter read only
  // its proxy property, before them, so a customizer's proxy, a settings key's, or the agent's PROXY_HOSTNAME left the
  // agent off, and failed a required one's app (November 23 review, #11)
  @Test
  void aCustomizersProxyStartsTheAgent() {
    runner
        .withBean(PrometheusProxyAgentCustomizer.class, () -> builder -> builder.proxy("localhost:" + closedPort()))
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(PrometheusProxyAgent.class).isRunning()).isTrue();
        });
  }

  @Test
  void aRequiredAgentWhoseCustomizerSetsTheProxyStarts() {
    runner
        .withPropertyValues("prometheus-proxy.agent.required=true")
        .withBean(PrometheusProxyAgentCustomizer.class, () -> builder -> builder.proxy("localhost:" + closedPort()))
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(PrometheusProxyAgent.class).isRunning()).isTrue();
        });
  }

  @Test
  void aProxySettingStartsTheAgent() throws IOException {
    runner
        .withPropertyValues("prometheus-proxy.agent.settings.proxy.hostname=localhost:" + freePort())
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(PrometheusProxyAgent.class).isRunning()).isTrue();
        });
  }

  @Test
  void aRequiredAgentWithABadSettingFailsTheApp() throws IOException {
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.required=true",
            "prometheus-proxy.agent.proxy=localhost:" + freePort(),
            "prometheus-proxy.agent.paths[0].path=",
            "prometheus-proxy.agent.paths[0].url=http://grinder:9100/metrics")
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .isInstanceOf(ConfigLoadException.class)
                .hasMessageContaining("A path is required"));
  }

  @Test
  void anAgentWithABadSettingStaysOffAndTheAppRuns() throws IOException {
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.proxy=localhost:" + freePort(),
            "prometheus-proxy.agent.paths[0].path=",
            "prometheus-proxy.agent.paths[0].url=http://grinder:9100/metrics")
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(PrometheusProxyAgent.class).isRunning()).isFalse();
        });
  }

  // The builder's stopTimeout, which caps how long the app's shutdown waits for the agent's stop: Spring's own phase
  // timeout doesn't, as stop() waits for it
  @Test
  void theStopTimeoutIsThirtySecondsUnlessThePropertySetsAnother() {
    runner.run(context -> assertThat(config(context)).contains("stopTimeout=30s"));
    runner
        .withPropertyValues("prometheus-proxy.agent.stop-timeout=5s")
        .run(context -> assertThat(config(context)).contains("stopTimeout=5s"));
  }

  // As the Ktor plugin's stop-timeout reads one, where Spring's default unit would make it milliseconds
  @Test
  void aStopTimeoutOfANumberAloneIsInSeconds() {
    runner
        .withPropertyValues("prometheus-proxy.agent.stop-timeout=10")
        .run(context -> assertThat(config(context)).contains("stopTimeout=10s"));
  }

  // As ${DASHBOARD_USER:} sets it with the variable unset: the agent refused a blank username and stayed off
  @Test
  void aBlankDashboardUsernameIsReadAsAdmin() {
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.dashboard.username=", "prometheus-proxy.agent.dashboard.password=hunter2")
        .run(context -> assertThat(config(context)).contains("username=admin"));
  }

  // The customizers add the handlers, after the properties, so a property the builder rejects fails before they're
  // added: the customizers still run, and their handlers are told, as of a start that fails
  @Test
  void aPropertyTheBuilderRejectsIsToldToACustomizersOnFailure() throws IOException {
    List<String> reasons = new CopyOnWriteArrayList<>();
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.proxy=localhost:" + freePort(), "prometheus-proxy.agent.stop-timeout=0s")
        .withBean(PrometheusProxyAgentCustomizer.class, () -> builder ->
            builder.onFailure((reason, e) -> reasons.add(reason)))
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(PrometheusProxyAgent.class).isRunning()).isFalse();
          assertThat(reasons).containsExactly("prometheus-proxy.agent.stop-timeout must be more than zero: PT0S");
        });
  }

  @Test
  void aCustomizerThatFailsIsToldToTheHandlersOfTheCustomizersBeforeAndAfterIt() throws IOException {
    runner
        .withPropertyValues("prometheus-proxy.agent.proxy=localhost:" + freePort())
        .withBean(Heard.class, () -> new Heard(new CopyOnWriteArrayList<>()))
        .withUserConfiguration(FailingCustomizers.class)
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(PrometheusProxyAgent.class).isRunning()).isFalse();
          assertThat(context.getBean(Heard.class).reasons())
              .containsExactly("before: the secret store is down", "after: the secret store is down");
        });
  }

  // As start() tells no handler: the app's start fails with why instead
  @Test
  void aRequiredAgentWhosePropertyTheBuilderRejectsFailsTheAppAndTellsNoHandler() throws IOException {
    List<String> reasons = new CopyOnWriteArrayList<>();
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.required=true",
            "prometheus-proxy.agent.proxy=localhost:" + freePort(),
            "prometheus-proxy.agent.stop-timeout=0s")
        .withBean(PrometheusProxyAgentCustomizer.class, () -> builder ->
            builder.onFailure((reason, e) -> reasons.add(reason)))
        .run(context -> {
          assertThat(context)
              .getFailure()
              .rootCause()
              .hasMessage("prometheus-proxy.agent.stop-timeout must be more than zero: PT0S");
          assertThat(reasons).isEmpty();
        });
  }

  // The builder's onFailure, which startIfConfigured tells: a customizer adds one, as it makes any other setting
  @Test
  void aCustomizersOnFailureIsToldWhyTheAgentCouldNotStart() throws IOException {
    List<String> reasons = new CopyOnWriteArrayList<>();
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.proxy=localhost:" + freePort(),
            "prometheus-proxy.agent.settings.scrapeTimeoutSecs=soon")
        .withBean(PrometheusProxyAgentCustomizer.class, () -> builder ->
            builder.onFailure((reason, e) -> reasons.add(reason)))
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(reasons).singleElement().asString().contains("scrapeTimeoutSecs");
        });
  }

  // One the builder takes but the agent rejects as it starts
  @Test
  void anAgentTheAgentRejectsStaysOffAndTheAppRuns() throws IOException {
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.proxy=localhost:" + freePort(),
            "prometheus-proxy.agent.settings.scrapeTimeoutSecs=soon")
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(PrometheusProxyAgent.class).isRunning()).isFalse();
        });
  }

  // A key the agent's config can't hold throws Typesafe Config's own exception as the settings are built
  @Test
  void anAgentWithASettingKeyItCantHoldStaysOffAndTheAppRuns() throws IOException {
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.proxy=localhost:" + freePort(), "prometheus-proxy.agent.settings[foo$bar]=1")
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(PrometheusProxyAgent.class).isRunning()).isFalse();
        });
  }

  // As a secret store that's down would, in the page's example
  @Test
  void aCustomizerThatFailsLeavesTheAgentOffAndTheAppRunning() throws IOException {
    runner
        .withPropertyValues("prometheus-proxy.agent.proxy=localhost:" + freePort())
        .withBean(PrometheusProxyAgentCustomizer.class, () -> builder -> {
          throw new UnsupportedOperationException("the secret store is down");
        })
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(PrometheusProxyAgent.class).isRunning()).isFalse();
        });
  }

  @Test
  void aRequiredAgentWhoseCustomizerFailsFailsTheApp() throws IOException {
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.required=true", "prometheus-proxy.agent.proxy=localhost:" + freePort())
        .withBean(PrometheusProxyAgentCustomizer.class, () -> builder -> {
          throw new UnsupportedOperationException("the secret store is down");
        })
        .run(context ->
            assertThat(context).getFailure().rootCause().hasMessageContaining("the secret store is down"));
  }

  // A checked exception, which Kotlin code can throw undeclared
  @Test
  void aRequiredAgentThatFailsWithACheckedExceptionFailsTheAppWithIt() throws IOException {
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.required=true", "prometheus-proxy.agent.proxy=localhost:" + freePort())
        .withBean(PrometheusProxyAgentCustomizer.class, () -> builder -> sneakyThrow(new IOException("unreachable")))
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .isInstanceOf(IOException.class)
                .hasMessage("unreachable"));
  }

  // A setting the builder takes but the agent rejects as it starts, as the Ktor plugin's test of its counterpart has:
  // only the agent's start() reaches it, which the starter calls for a required agent, where startIfConfigured() would
  // log it and leave the app running without the agent. The other required tests fail before the starter picks either
  // (November 23 review, #47).
  @Test
  void aRequiredAgentTheAgentRejectsFailsTheApp() throws IOException {
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.required=true",
            "prometheus-proxy.agent.proxy=localhost:" + freePort(),
            "prometheus-proxy.agent.trust-certificate=not a certificate")
        .run(context ->
            assertThat(causes(context.getStartupFailure())).hasAtLeastOneElementOfType(ConfigLoadException.class));
  }

  // The docs site's Spring Boot Starter page says so: a certificate the agent can't read doesn't stop the app
  @Test
  void anAgentWithACertificateItCantReadStaysOffAndTheAppRuns() throws IOException {
    runner
        .withPropertyValues(
            "prometheus-proxy.agent.proxy=localhost:" + freePort(),
            "prometheus-proxy.agent.trust-certificate=not a certificate")
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(PrometheusProxyAgent.class).isRunning()).isFalse();
        });
  }

  // By Spring Boot's rules, as the page gives them: the prefix's dash goes, and the variable sets the property
  @Test
  void anEnvironmentVariableSetsAProperty() {
    runner
        .withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(environment(
            Map.of("PROMETHEUSPROXY_AGENT_NAME", "from-the-environment"))))
        .run(context -> assertThat(config(context)).contains("name=from-the-environment"));
  }

  // Which the page warns of: a settings key from an environment variable loses its case, so it names no setting
  @Test
  void aSettingsKeyFromAnEnvironmentVariableIsLowercased() {
    runner
        .withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(environment(
            Map.of("PROMETHEUSPROXY_AGENT_SETTINGS_SCRAPETIMEOUTSECS", "7"))))
        .run(context -> assertThat(config(context)).contains("scrapetimeoutsecs=7"));
  }

  // Lifecycle's contract: start() on a running component does nothing, rather than starting a second agent and losing
  // the first one's handle, so nothing could stop it
  @Test
  void startingARunningAgentAgainKeepsIt() throws IOException {
    runner
        .withPropertyValues("prometheus-proxy.agent.proxy=localhost:" + freePort())
        .run(context -> {
          PrometheusProxyAgent agent = context.getBean(PrometheusProxyAgent.class);
          EmbeddedAgentInfo first = agent.agent().orElseThrow();
          agent.start();
          assertThat(agent.agent()).containsSame(first);
        });
  }

  // Labels with no path would do nothing, so the starter says so rather than drop them unseen
  @Test
  void metricsProxyPathLabelsWithoutAPathAreWarnedOf() {
    List<String> lines = agentLog(() ->
        runner
            .withPropertyValues("prometheus-proxy.agent.metrics-proxy-path-labels.team=coffee")
            .run(context -> assertThat(config(context)).doesNotContain("proxyPath")));

    assertThat(lines)
        .contains(
            "prometheus-proxy.agent.metrics-proxy-path-labels is set without metrics-proxy-path, so it does nothing");
  }

  // A customizer can point the agent elsewhere, so the line that says it started names no proxy: the line before it
  // gives the settings it starts with, and the agent logs the proxy it connects to
  @Test
  void theStartedLineNamesNoProxyTheAgentMightNotUse() throws IOException {
    String fromTheProperty = "localhost:" + freePort();
    List<String> lines = agentLog(() ->
        runner
            .withPropertyValues("prometheus-proxy.agent.proxy=" + fromTheProperty)
            .withBean(PrometheusProxyAgentCustomizer.class, () -> builder -> builder.proxy("localhost:" + closedPort()))
            .run(context -> assertThat(context.getBean(PrometheusProxyAgent.class).isRunning()).isTrue()));

    assertThat(lines).anyMatch(line -> line.startsWith("Prometheus agent orders started"));
    assertThat(lines).noneMatch(line -> line.startsWith("Prometheus agent") && line.contains(fromTheProperty));
  }

  // An app's own agents, more than one, which a health indicator can't choose between: the app starts without one
  @Test
  void twoAgentsOfTheAppsOwnGetNoHealthIndicatorAndTheAppRuns() {
    runner
        .withUserConfiguration(TwoAgents.class)
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBeansOfType(PrometheusProxyAgent.class)).hasSize(2);
          assertThat(context).doesNotHaveBean("prometheusAgentHealthIndicator");
        });
  }

  @Test
  void anAgentThatIsOffIsUnknownToHealth() {
    runner.run(context -> {
      Health health = context.getBean("prometheusAgentHealthIndicator", HealthIndicator.class).health();
      assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
      assertThat(health.getDetails()).containsEntry("agent", "off");
    });
  }

  // Never DOWN, so a proxy that's away doesn't take the app out of a load balancer
  @Test
  void anAgentStillConnectingIsUnknownToHealth() throws IOException {
    runner
        .withPropertyValues("prometheus-proxy.agent.proxy=localhost:" + freePort())
        .run(context -> {
          Health health = context.getBean("prometheusAgentHealthIndicator", HealthIndicator.class).health();
          assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
          assertThat(health.getDetails()).containsEntry("agent", "orders").containsEntry("proxy", "reconnecting");
        });
  }

  // An agent that has stopped behind the handle the starter holds, as one a JVM Error ends does, won't connect again,
  // so it isn't shown as reconnecting, which it was for as long as the app ran (December 16 review, #40). Still UNKNOWN,
  // never DOWN.
  @Test
  void anAgentThatStoppedIsUnknownToHealthAsStopped() throws IOException {
    runner
        .withPropertyValues("prometheus-proxy.agent.proxy=localhost:" + freePort())
        .run(context -> {
          context.getBean(PrometheusProxyAgent.class).agent().orElseThrow().shutdown();

          Health health = context.getBean("prometheusAgentHealthIndicator", HealthIndicator.class).health();
          assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
          assertThat(health.getDetails())
              .containsEntry("agent", "orders")
              .containsEntry("proxy", "stopped")
              .doesNotContainKey("failure");
        });
  }

  // One a JVM Error ended names the Error's class, which tells an OutOfMemoryError from a library at the wrong version
  @Test
  void anAgentThatFailedIsUnknownToHealthWithItsFailure() {
    EmbeddedAgentInfo failed = mock(EmbeddedAgentInfo.class);
    when(failed.getAgentName()).thenReturn("orders");
    when(failed.getFailure()).thenReturn(new OutOfMemoryError("Java heap space"));
    PrometheusProxyAgent agent = mock(PrometheusProxyAgent.class);
    when(agent.agent()).thenReturn(Optional.of(failed));

    Health health = new PrometheusProxyAgentHealthIndicator(agent).health();

    assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
    assertThat(health.getDetails())
        .containsEntry("agent", "orders")
        .containsEntry("proxy", "stopped")
        .containsEntry("failure", "java.lang.OutOfMemoryError");
  }

  @Test
  void theHealthIndicatorCanBeTurnedOff() {
    runner
        .withPropertyValues("management.health.prometheusagent.enabled=false")
        .run(context -> {
          assertThat(context).hasSingleBean(PrometheusProxyAgent.class);
          assertThat(context).doesNotHaveBean("prometheusAgentHealthIndicator");
        });
  }

  @Test
  void withoutSpringBootHealthThereIsNoHealthIndicator() {
    runner
        .withClassLoader(new FilteredClassLoader("org.springframework.boot.health"))
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).hasSingleBean(PrometheusProxyAgent.class);
          assertThat(context).doesNotHaveBean("prometheusAgentHealthIndicator");
        });
  }

  private static String config(AssertableApplicationContext context) throws Exception {
    return context.getBean(PrometheusProxyAgent.class).config().toString();
  }

  // Variables as the process environment gives them, which Spring Boot maps to properties by its rules
  private static SystemEnvironmentPropertySource environment(Map<String, Object> variables) {
    return new SystemEnvironmentPropertySource("test-" + SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables);
  }

  // A throwable and its causes, outermost first; none for null
  private static List<Throwable> causes(Throwable failure) {
    List<Throwable> causes = new ArrayList<>();
    for (Throwable cause = failure; cause != null && !causes.contains(cause); cause = cause.getCause()) {
      causes.add(cause);
    }
    return causes;
  }

  // Throws a checked exception undeclared, as Kotlin code called from Java can
  @SuppressWarnings("unchecked")
  private static <E extends Throwable> void sneakyThrow(Throwable e) throws E {
    throw (E) e;
  }

  private static Properties version(String version) {
    Properties properties = new Properties();
    properties.setProperty("version", version);
    return properties;
  }

  private static int freePort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  // freePort() for a lambda, which can't throw IOException
  private static int closedPort() {
    try {
      return freePort();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  // The lines PrometheusProxyAgent logs while run runs, at INFO whatever level another test left its logger at
  private static List<String> agentLog(Runnable run) {
    Logger logger = (Logger) LoggerFactory.getLogger(PrometheusProxyAgent.class);
    ListAppender<ILoggingEvent> events = new ListAppender<>();
    events.start();
    Level level = logger.getLevel();
    logger.setLevel(Level.INFO);
    logger.addAppender(events);
    try {
      run.run();
    } finally {
      logger.detachAppender(events);
      logger.setLevel(level);
    }
    return events.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
  }

  @Configuration(proxyBeanMethods = false)
  static class TwoAgents {
    @Bean
    PrometheusProxyAgent east(ApplicationContext context) {
      return new PrometheusProxyAgent(new PrometheusProxyAgentProperties(), context);
    }

    @Bean
    PrometheusProxyAgent west(ApplicationContext context) {
      return new PrometheusProxyAgent(new PrometheusProxyAgentProperties(), context);
    }
  }

  // What the handlers FailingCustomizers adds were told
  record Heard(List<String> reasons) {}

  // A customizer that fails between two that add a handler each
  @Configuration(proxyBeanMethods = false)
  static class FailingCustomizers {
    @Bean
    @Order(1)
    PrometheusProxyAgentCustomizer before(Heard heard) {
      return builder -> builder.onFailure((reason, e) -> heard.reasons().add("before: " + reason));
    }

    @Bean
    @Order(2)
    PrometheusProxyAgentCustomizer failing() {
      return builder -> {
        throw new UnsupportedOperationException("the secret store is down");
      };
    }

    @Bean
    @Order(3)
    PrometheusProxyAgentCustomizer after(Heard heard) {
      return builder -> builder.onFailure((reason, e) -> heard.reasons().add("after: " + reason));
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class Customizers {
    @Bean
    @Order(2)
    PrometheusProxyAgentCustomizer second() {
      return builder -> builder.name("second");
    }

    @Bean
    @Order(1)
    PrometheusProxyAgentCustomizer first() {
      return builder -> builder.name("first").setting("scrapeTimeoutSecs", 9);
    }
  }
}
