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

package io.prometheus.agent

import ch.qos.logback.classic.Level
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain as shouldContainElement
import io.kotest.matchers.collections.shouldNotBeIn
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.prometheus.common.ConfigLoadException
import io.prometheus.common.TestPorts.AGENT_ADMIN_PORT
import io.prometheus.common.TestPorts.AGENT_DASHBOARD_PORT
import io.prometheus.common.TestPorts.PROXY_DASHBOARD_PORT
import io.prometheus.common.agentOptions
import io.prometheus.common.agentOptionsFromConfig
import io.prometheus.common.captureLogs
import io.prometheus.common.shouldBeRejected

/**
 * The agent dashboard's options, `agent.dashboard` and the `--dashboard*` flags, which the agent resolves as the proxy
 * resolves its own (`ProxyDashboardOptionsTest`): their defaults, what they refuse while the dashboard is on, and what
 * is logged at startup, naming the agent's settings.
 */
class AgentDashboardOptionsTest : StringSpec() {
  private fun options(args: List<String> = emptyList()) = agentOptions(args, exitOnMissingConfig = false)

  init {
    // Off unless asked for, as the proxy's is: an agent embedded in another app must not open a port of its own.
    "the agent's dashboard should be off by default" {
      options().dashboardEnabled.shouldBeFalse()
    }

    "the agent's dashboard should default to port $AGENT_DASHBOARD_PORT, apart from the admin port and the proxy's" {
      options().apply {
        dashboardPort shouldBe AGENT_DASHBOARD_PORT
        dashboardPort shouldNotBeIn listOf(AGENT_ADMIN_PORT, PROXY_DASHBOARD_PORT)
        dashboardPath shouldBe "dashboard"
        dashboardHost shouldBe "0.0.0.0"
      }
    }

    "the agent's dashboard should be settable from the command line, as the proxy's is" {
      options(["--dashboard", "--dashboard_port", "9123", "--dashboard_path", "agent", "--dashboard_host", "127.0.0.1"])
        .apply {
          dashboardEnabled.shouldBeTrue()
          dashboardPort shouldBe 9123
          dashboardPath shouldBe "agent"
          dashboardHost shouldBe "127.0.0.1"
        }
    }

    "the agent's dashboard settings should be read from the agent's config, not the proxy's" {
      agentOptionsFromConfig(
        """
        proxy.dashboard { enabled = false, port = 9001 }
        agent.dashboard { enabled = true, port = 9002, path = "agent-dash", host = "127.0.0.1" }
        """,
      ).apply {
        dashboardEnabled.shouldBeTrue()
        dashboardPort shouldBe 9002
        dashboardPath shouldBe "agent-dash"
        dashboardHost shouldBe "127.0.0.1"
      }
    }

    // Refused as every agent setting is, with a ConfigLoadException an embedded host can catch.
    "an out-of-range port, or an empty path or a blank host while it is on, should be refused" {
      shouldBeRejected { options(["--dashboard_port", "70000"]) }.message.shouldNotBeNull() shouldContain
        "dashboardPort"
      shouldBeRejected {
        agentOptionsFromConfig("""agent.dashboard { enabled = true, path = "" }""")
      }.message.shouldNotBeNull() shouldContain "dashboardPath is empty"
      shouldBeRejected {
        agentOptionsFromConfig("""agent.dashboard { enabled = true, host = " " }""")
      }.message.shouldNotBeNull() shouldContain "dashboardHost is blank"
    }

    "a non-positive maxSessions or refreshIntervalSecs should be refused while the dashboard is on, naming it" {
      listOf("maxSessions", "refreshIntervalSecs").forEach { name ->
        shouldBeRejected {
          agentOptionsFromConfig("""agent.dashboard { enabled = true, $name = 0 }""")
        }.message.shouldNotBeNull() shouldContain "dashboard.$name"
        // Off, and shown on no proxy, it isn't used, so it isn't checked.
        agentOptionsFromConfig("""agent.dashboard { $name = 0, showOnProxy = false }""")
          .dashboardEnabled
          .shouldBeFalse()
      }
    }

    // At 0 no path would keep a scrape, so every path's history strip and Recent scrapes would stay empty, and the
    // activity feed would keep no line.
    "a non-positive pathHistorySize or activityLogSize should be refused while the dashboard is on, and logged" {
      listOf("pathHistorySize", "activityLogSize").forEach { name ->
        shouldBeRejected {
          agentOptionsFromConfig("""agent.dashboard { enabled = true, $name = 0 }""")
        }.message.shouldNotBeNull() shouldContain "dashboard.$name"
        agentOptionsFromConfig("""agent.dashboard { $name = 0, showOnProxy = false }""")
          .dashboardEnabled
          .shouldBeFalse()
      }
      captureLogs<AgentOptions>(Level.INFO) { options(["--dashboard"]) }
        .map { it.formattedMessage }
        .apply {
          this shouldContainElement "dashboard.pathHistorySize: 20"
          this shouldContainElement "dashboard.activityLogSize: 500"
        }
    }

    // A proxy's view of the dashboard is sent at its refresh interval, from the feed and the history, with the
    // dashboard off: at 0 the relay would send in a tight loop. The dashboard's own sessions it doesn't use.
    "a non-positive refresh interval or feed or history size should be refused while the agent shows on the proxy" {
      listOf("refreshIntervalSecs", "pathHistorySize", "activityLogSize").forEach { name ->
        listOf(0, -1).forEach { value ->
          shouldBeRejected {
            agentOptionsFromConfig("""agent.dashboard { $name = $value }""")
          }.message.shouldNotBeNull() shouldContain "dashboard.$name must be > 0: $value"
        }
        agentOptionsFromConfig("""agent.dashboard { $name = 0, showOnProxy = false }""")
          .dashboardEnabled
          .shouldBeFalse()
      }
      agentOptionsFromConfig("""agent.dashboard { maxSessions = 0 }""").dashboardEnabled.shouldBeFalse()
    }

    "the agent's login should be off, with the username admin, until a password is set" {
      options(["--dashboard"]).apply {
        dashboardUsername shouldBe "admin"
        dashboardPassword shouldBe ""
      }
    }

    "a password should turn the agent's login on, logged with its username and the password masked" {
      var options: AgentOptions? = null
      val logs =
        captureLogs<AgentOptions>(Level.INFO) {
          options = agentOptionsFromConfig("""agent.dashboard { enabled = true, password = "$LOGIN_PASSWORD" }""")
        }
      options.shouldNotBeNull().dashboardPassword shouldBe LOGIN_PASSWORD
      val messages = logs.map { it.formattedMessage }
      messages shouldContainElement "dashboard login: on, dashboardUsername: admin, dashboardPassword: ***"
      messages.none { LOGIN_PASSWORD in it }.shouldBeTrue()
      logs.none { it.level == Level.WARN && "no authentication" in it.formattedMessage }.shouldBeTrue()
    }

    "without a login, an agent dashboard on all interfaces should warn, naming the agent's settings" {
      captureLogs<AgentOptions>(Level.INFO) { options(["--dashboard"]) }
        .single { it.level == Level.WARN && "no authentication" in it.formattedMessage }
        .formattedMessage
        .apply {
          this shouldContain "agent.dashboard.password (DASHBOARD_PASSWORD)"
          this shouldContain "agent.dashboard.host"
          this shouldContain "agent.dashboard.allowedHosts"
          this shouldNotContain "proxy.dashboard"
        }
    }

    "an agent login the dashboard can't check should fail startup, naming the agent's setting and no value" {
      shouldBeRejected {
        agentOptionsFromConfig(
          """agent.dashboard { enabled = true, username = "ops:team", password = "$LOGIN_PASSWORD" }""",
        )
      }.message.shouldNotBeNull().apply {
        this shouldContain "agent.dashboard.username can't contain a colon"
        this shouldNotContain LOGIN_PASSWORD
      }
    }

    // A list, so only a config file sets it, as the proxy's is; TrustedProxiesTest has each rule. Unchecked with the
    // dashboard off, as its other settings are.
    "the agent's trustedProxies should be read from its config and logged, and refuse an entry that isn't one" {
      var options: AgentOptions? = null
      captureLogs<AgentOptions>(Level.INFO) {
        options = agentOptionsFromConfig("""agent.dashboard { enabled = true, trustedProxies = ["10.0.0.5", "::1"] }""")
      }.map { it.formattedMessage } shouldContainElement "dashboard.trustedProxies: 10.0.0.5, ::1"
      options.shouldNotBeNull().dashboardTrustedProxies.entries shouldBe listOf("10.0.0.5", "::1")
      shouldBeRejected {
        agentOptionsFromConfig("""agent.dashboard { enabled = true, trustedProxies = ["nginx"] }""")
      }.message.shouldNotBeNull() shouldContain "agent.dashboard.trustedProxies entry 'nginx' isn't an IP address"
      agentOptionsFromConfig("""agent.dashboard.trustedProxies = ["nginx"]""").dashboardTrustedProxies.entries
        .shouldBeEmpty()
    }

    "the agent's framing should be logged while it's on, the default, and only with its dashboard on" {
      fun framingLines(dashboard: String) =
        captureLogs<AgentOptions>(Level.INFO) { agentOptionsFromConfig("agent.dashboard { $dashboard }") }
          .map { it.formattedMessage }
          .filter { it.startsWith("dashboard framing") }

      framingLines("enabled = true") shouldBe listOf(AGENT_FRAMING_LINE)
      framingLines("enabled = true, framingEnabled = false").shouldBeEmpty()
      framingLines("enabled = false").shouldBeEmpty()
    }
  }

  private companion object {
    const val LOGIN_PASSWORD = "s3cret-Passw0rd"
    const val AGENT_FRAMING_LINE =
      "dashboard framing: on; any web page can show the dashboard in a frame; " +
        "set agent.dashboard.framingEnabled = false to refuse it"
  }
}
