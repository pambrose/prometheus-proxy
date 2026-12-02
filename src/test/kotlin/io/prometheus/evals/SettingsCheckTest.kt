/*
 * Copyright © 2026 Paul Ambrose
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.evals

import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import java.io.File

// unknownSettings finds the settings, variables, properties, and chart values a coding agent's files give that a
// release doesn't have. The release is the checkout's, with a small starter metadata, so the spec runs without git.
class SettingsCheckTest : StringSpec() {
  private val release =
    Release.of(
      version = "test",
      configConf = File("config/config.conf").readText(),
      envVarsKt = File("src/main/kotlin/io/prometheus/common/EnvVars.kt").readText(),
      environmentSettingKt = File("src/main/kotlin/io/prometheus/agent/EnvironmentSetting.kt").readText(),
      starterMetadata = STARTER_METADATA,
      chartValues =
        mapOf(
          "prometheus-proxy" to File("charts/prometheus-proxy/values.yaml").readText(),
          "prometheus-agent" to File("charts/prometheus-agent/values.yaml").readText(),
        ),
      chartTemplates =
        mapOf("prometheus-agent" to File("charts/prometheus-agent/templates").listFiles()!!.map { it.readText() }),
    )

  private fun files(vararg entries: Pair<String, String>): File {
    val dir = tempdir()
    entries.forEach { (name, text) -> File(dir, name).apply { parentFile.mkdirs() }.writeText(text) }
    return dir
  }

  init {
    "a HOCON key the release doesn't declare should be unknown, and one it does should not" {
      val dir = files("agent.conf" to "agent { scrapeTimeoutSec = 5, scrapeTimeoutSecs = 5 }")
      unknownSettings(dir, release) shouldBe ["agent.conf: agent.scrapeTimeoutSec"]
    }

    "a setting() key should be checked under agent, and a list setting taken whole" {
      val dir =
        files("App.java" to """b.setting("scrapeTimeoutSec", 5).setting("proxy.endpoints", List.of("a:1"));""")
      unknownSettings(dir, release) shouldBe ["App.java: agent.scrapeTimeoutSec"]
    }

    "a Spring Boot property should match in any of its relaxed forms, and settings.<key> be an agent setting" {
      val dir = files("src/main/resources/application.yml" to SPRING_YML)
      unknownSettings(dir, release) shouldBe
        [
          "src/main/resources/application.yml: agent.scrapeTimeoutSec",
          "src/main/resources/application.yml: prometheus-proxy.agent.proxy-url",
        ]
    }

    "a properties file should be checked as a YAML one is" {
      val dir =
        files(
          "application.properties" to
            """
            prometheus-proxy.agent.stop_timeout=5
            prometheus-proxy.agent.proxy-url=x
            prometheus-proxy.agent.settings.scrapeTimeoutSec=5
            """.trimIndent(),
        )
      unknownSettings(dir, release) shouldBe
        [
          "application.properties: agent.scrapeTimeoutSec",
          "application.properties: prometheus-proxy.agent.proxy-url",
        ]
    }

    "the Ktor plugin's section should be checked against the starter's properties" {
      val dir =
        files(
          "src/main/resources/application.conf" to """prometheus-proxy.agent { proxy = "p:50051", proxyUrl = "x" }""",
        )
      unknownSettings(dir, release) shouldBe ["src/main/resources/application.conf: prometheus-proxy.agent.proxyUrl"]
    }

    "an agent or proxy container's variable should be one the release reads, but for JAVA_ ones" {
      val dir = files("compose.yaml" to COMPOSE)
      unknownSettings(dir, release) shouldBe ["compose.yaml: NOT_A_VARIABLE"]
    }

    "a values key the chart doesn't declare should be unknown, but not one under a free-form map or a list" {
      val dir = files("agent-values.yaml" to AGENT_VALUES)
      unknownSettings(dir, release) shouldBe
        ["agent-values.yaml: agent.scrapeTimeoutSec", "agent-values.yaml: tls.enabled"]
    }

    "a values file's env names should be checked, and a proxy's values against the proxy chart" {
      val dir =
        files(
          "proxy-values.yaml" to
            """
            httpPort: 8080
            httpPorts: 8080
            agentPort: 50051
            dashboard:
              enabled: true
            env:
              - name: PROXY_PORT
                value: "1"
              - name: NOT_A_VARIABLE
                value: "1"
            """.trimIndent(),
        )
      unknownSettings(dir, release) shouldBe ["proxy-values.yaml: NOT_A_VARIABLE", "proxy-values.yaml: httpPorts"]
    }

    "a file that doesn't parse should be a finding, whatever its kind" {
      val dir =
        files(
          "agent.conf" to "agent { pathConfigs = [",
          "agent-values.yaml" to "tls: [unclosed",
          "application.yml" to "a: b: c: [",
          "application.properties" to "prometheus-proxy.agent.proxy=\\u12",
          "ok.conf" to "agent { scrapeTimeoutSecs = 5 }",
        )
      unknownSettings(dir, release) shouldBe
        [
          "agent-values.yaml: doesn't parse",
          "agent.conf: doesn't parse",
          "application.properties: doesn't parse",
          "application.yml: doesn't parse",
        ]
    }

    "a mandatory substitution should not stop a config's keys from being checked" {
      val dir =
        files(
          "src/main/resources/application.conf" to
            "prometheus-proxy.agent { proxy = \${PROMETHEUS_PROXY}, proxyUrl = \"x\" }",
          "agent.conf" to "agent { proxy.hostname = \${PROXY_HOST}, scrapeTimeoutSec = 5 }",
        )
      unknownSettings(dir, release) shouldBe
        [
          "agent.conf: agent.scrapeTimeoutSec",
          "src/main/resources/application.conf: prometheus-proxy.agent.proxyUrl",
        ]
    }

    "anchors and aliases in a compose file should parse, and a merge key's variables be checked" {
      val dir =
        files(
          "compose.yaml" to
            """
            x-agent: &agent
              image: pambrose/prometheus-agent:4.8.0
              environment: &env
                PROXY_HOSTNAME: proxy:50051
                FROM_ANCHOR: x
            services:
              a:
                <<: *agent
              b:
                image: pambrose/prometheus-agent:4.8.0
                environment:
                  <<: *env
                  NOT_A_VARIABLE: "1"
            """.trimIndent(),
        )
      unknownSettings(dir, release) shouldBe
        ["compose.yaml: FROM_ANCHOR", "compose.yaml: NOT_A_VARIABLE"]
    }

    "anchors in a values file should parse and be checked" {
      val dir =
        files(
          "agent-values.yaml" to
            """
            podAnnotations: &annotations
              x: y
            podLabels: *annotations
            typo: 1
            """.trimIndent(),
        )
      unknownSettings(dir, release) shouldBe ["agent-values.yaml: typo"]
    }

    "a Spring Boot file of profile documents should be checked in each, and a comment-only one should be clean" {
      val dir =
        files(
          "a/application.yml" to
            """
            prometheus-proxy.agent.proxy: p:1
            ---
            spring.config.activate.on-profile: prod
            prometheus-proxy:
              agent:
                proxy-url: x
            """.trimIndent(),
          "b/application.yml" to "# nothing here yet\n",
          "c/application.yml" to "",
          "d/application.yml" to "---\n# only comments\n---\n",
        )
      unknownSettings(dir, release) shouldBe ["a/application.yml: prometheus-proxy.agent.proxy-url"]
    }

    "a value a chart's templates pass through toYaml should be free-form, and another key still unknown" {
      val dir =
        files(
          "agent-values.yaml" to
            """
            resources:
              limits:
                cpu: 500m
            securityContext:
              runAsNonRoot: true
            livenessProbe:
              timeoutSeconds: 3
            podAnnotations:
              any: thing
            resource: {}
            """.trimIndent(),
        )
      unknownSettings(dir, release) shouldBe ["agent-values.yaml: resource"]
    }

    "freeFormValues should take toYaml's values, and toYaml . from the nearest with" {
      freeFormValues(
        """
        {{- with .Values.podAnnotations }}
        {{- toYaml . | nindent 8 }}
        {{- end }}
        {{- toYaml .Values.resources | nindent 12 }}
        {{ .Values.image.tag }}
        """.trimIndent(),
      ) shouldBe ["podAnnotations", "resources"].toSet()
    }

    "an empty or substituted section should have no leaves, so no finding" {
      val dir =
        files(
          "a.conf" to "prometheus-proxy.agent { settings {} }",
          "b.conf" to "prometheus-proxy.agent = ${'$'}{AGENT_SECTION}",
          "c.conf" to "prometheus-proxy.agent {}",
        )
      unknownSettings(dir, release) shouldBe []
    }

    "a config's includes should contribute nothing: no URL fetched, no file read, its own keys still checked" {
      val dir =
        files(
          "agent.conf" to
            """
            include url("http://127.0.0.1:1/x")
            include file("/etc/passwd")
            include "agent-other.conf"
            agent { scrapeTimeoutSec = 5 }
            """.trimIndent(),
        )
      unknownSettings(dir, release) shouldBe ["agent.conf: agent.scrapeTimeoutSec"]
    }

    "a release's envVars should hold the agent's and the embedded agent's variables" {
      release.envVars.containsAll(
        ["PROXY_HOSTNAME", "AGENT_TOKEN", "PROMETHEUS_PROXY", "PROMETHEUS_AGENT_TOKEN"],
      ) shouldBe
        true
    }
  }

  private companion object {
    val STARTER_METADATA =
      """
      {"properties":[
        {"name":"prometheus-proxy.agent.proxy","type":"java.lang.String"},
        {"name":"prometheus-proxy.agent.stop-timeout","type":"java.time.Duration"},
        {"name":"prometheus-proxy.agent.settings","type":"java.util.Map<java.lang.String,java.lang.String>"}
      ]}
      """.trimIndent()

    val SPRING_YML =
      """
      prometheus-proxy:
        agent:
          proxy: p:50051
          stop-timeout: 5s
          stopTimeout: 5s
          stop_timeout: 5s
          proxy-url: x
          settings:
            scrapeTimeoutSecs: 5
            scrapeTimeoutSec: 5
      """.trimIndent()

    val COMPOSE =
      """
      services:
        agent:
          image: pambrose/prometheus-agent:4.8.0
          environment:
            - PROXY_HOSTNAME=proxy:50051
            - JAVA_OPTS=-Xmx1g
            - NOT_A_VARIABLE=1
        redis:
          image: redis:7
          environment:
            ANYTHING: x
      """.trimIndent()

    val AGENT_VALUES =
      """
      tls:
        enabled: true
      podAnnotations:
        x: y
      env:
        - name: AGENT_NAME
          value: a
      config: "agent { scrapeTimeoutSec = 5 }"
      """.trimIndent()
  }
}
