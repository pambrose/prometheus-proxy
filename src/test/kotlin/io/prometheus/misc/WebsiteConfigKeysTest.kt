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

package io.prometheus.misc

import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigValueType
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.prometheus.proxy.ProxyOptions
import java.io.File
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.NANOSECONDS

// HOCON doesn't reject a key it doesn't know, so an operator who copies a misnamed key from the website gets no error,
// and the setting silently keeps its default. Every proxy. and agent. key the pages name must be in the reference
// config, which declares them all with their defaults, and a default the pages give must be the one it declares, or,
// for a setting it leaves to gRPC, gRPC's. The settings tables' options, variables, and links are CliReferenceTest's.
class WebsiteConfigKeysTest : StringSpec() {
  private val reference by lazy { ConfigFactory.parseFile(File(REFERENCE_CONFIG)) }

  // The config key an inline code span or a table cell names, if it names one, alone or with a value assigned to it.
  private fun keyNamedIn(code: String): String? = CONFIG_KEY.matchEntire(code.trim())?.groupValues?.get(1)

  // The key a table cell names: the whole cell a code span, or, as the configuration pages give a key over its option
  // and variable, a code span linked to the key's row in the CLI Reference.
  private fun keyOfCell(cell: String): String? =
    when {
      cell.length > 1 && cell.startsWith("`") && cell.endsWith("`") -> keyNamedIn(cell.trim('`'))
      else -> LINKED_KEY.find(cell)?.let { keyNamedIn(it.groupValues[1]) }
    }

  // Each key a table row names, with the row's cell under a Default column, for the tables that have one. A blank
  // or quoted default is given as the string it stands for.
  private fun documentedDefaults(prose: String): List<Pair<String, String>> {
    val defaults = mutableListOf<Pair<String, String>>()
    var header: List<String>? = null
    for (line in prose.lines()) {
      val columns = header
      val cells = line.trim().removeSurrounding("|").split("|").map { it.trim() }
      when {
        !line.startsWith("|") -> {
          header = null
        }

        columns == null -> {
          header = cells
        }

        else -> {
          val column = columns.indexOf("Default")
          val key = cells.firstNotNullOfOrNull(::keyOfCell)
          if (key != null && column in cells.indices)
            defaults += key to cells[column].removeSurrounding("\"")
        }
      }
    }
    return defaults
  }

  // Whether the reference config declares [default] for [key]. Lists and objects have no one default to give. A tscfg
  // spec gives its default after its type, "double | 1.0", and one of -1, "long | -1", leaves the setting to gRPC's own
  // default, which the pages give instead.
  private fun declares(
    key: String,
    default: String,
  ): Boolean {
    val value = reference.getValue(key)
    return when (value.valueType()) {
      ConfigValueType.NUMBER, ConfigValueType.BOOLEAN -> {
        value.unwrapped().toString() == default
      }

      ConfigValueType.STRING -> {
        val declared = value.unwrapped() as String
        val spec = TSCFG_SPEC.matchEntire(declared)?.groupValues?.get(1)
        when (spec) {
          null -> declared == default
          GRPC_DEFAULT_SPEC -> grpcDefaults[key] == default
          else -> spec == default
        }
      }

      else -> {
        true
      }
    }
  }

  // gRPC's own default for each setting the reference config leaves to it, as the pages give it: in seconds, or INT_MAX
  // for none. The proxy's builder starts from gRPC's server defaults, and the agent's from its client defaults, which
  // leave keepalive off.
  private val grpcDefaults: Map<String, String> by lazy {
    fun seconds(constant: String) = NANOSECONDS.toSeconds(grpcUtil(constant)).toString()
    mapOf(
      "proxy.grpc.handshakeTimeoutSecs" to MILLISECONDS.toSeconds(grpcHandshakeTimeoutMillis()).toString(),
      "proxy.grpc.keepAliveTimeSecs" to seconds("DEFAULT_SERVER_KEEPALIVE_TIME_NANOS"),
      "proxy.grpc.keepAliveTimeoutSecs" to seconds("DEFAULT_SERVER_KEEPALIVE_TIMEOUT_NANOS"),
      "proxy.grpc.permitKeepAliveTimeSecs" to seconds("DEFAULT_SERVER_PERMIT_KEEPALIVE_TIME_NANOS"),
      "proxy.grpc.maxConnectionIdleSecs" to NO_LIMIT,
      "proxy.grpc.maxConnectionAgeSecs" to NO_LIMIT,
      "proxy.grpc.maxConnectionAgeGraceSecs" to NO_LIMIT,
      "agent.grpc.keepAliveTimeSecs" to NO_LIMIT,
      "agent.grpc.keepAliveTimeoutSecs" to seconds("DEFAULT_KEEPALIVE_TIMEOUT_NANOS"),
    )
  }

  // A constant of gRPC's GrpcUtil, which is in grpc-core, on the tests' runtime classpath only
  private fun grpcUtil(name: String) = Class.forName("io.grpc.internal.GrpcUtil").getField(name).getLong(null)

  // The handshake timeout a gRPC server builder starts with, which gRPC keeps in a private constant
  private fun grpcHandshakeTimeoutMillis() =
    Class
      .forName("io.grpc.internal.ServerImplBuilder")
      .getDeclaredField("DEFAULT_HANDSHAKE_TIMEOUT_MILLIS")
      .apply { isAccessible = true }
      .getLong(null)

  init {
    "every proxy and agent config key named on the website should be in config/config.conf" {
      val named =
        WebsitePages.inlineCode.mapValues { (page, code) ->
          code.mapNotNull(::keyNamedIn).filterNot { it in NOT_KEYS + NOT_KEYS_ON_PAGE[page].orEmpty() }
        }
      named.values.flatten().shouldNotBeEmpty()
      named
        .mapValues { (_, keys) -> keys.filterNot(reference::hasPath).distinct() }
        .filterValues { it.isNotEmpty() } shouldBe emptyMap()
    }

    // A key the reference config doesn't declare is left to the check above. A key left to gRPC is given gRPC's
    // default.
    "every proxy and agent config key default in the website's tables should be the one config/config.conf has" {
      val defaults =
        WebsitePages.prose.mapValues { (page, prose) ->
          documentedDefaults(prose).filter { (key, _) ->
            reference.hasPath(key) && key !in NOT_CONFIG_DEFAULTS_ON_PAGE[page].orEmpty()
          }
        }
      defaults.values.flatten().shouldNotBeEmpty()
      defaults
        .mapValues { (_, rows) -> rows.filterNot { (key, default) -> declares(key, default) } }
        .filterValues { it.isNotEmpty() } shouldBe emptyMap()
    }

    // Every setting the reference config leaves to gRPC has a default to compare with, and the ones the proxy's startup
    // log and dashboard show as gRPC's are gRPC's.
    "gRPC's defaults should be known for every setting left to gRPC, and be the ones ProxyOptions shows" {
      val leftToGrpc =
        reference.entrySet().filter { (_, value) ->
          (value.unwrapped() as? String)?.let { TSCFG_SPEC.matchEntire(it)?.groupValues?.get(1) } == GRPC_DEFAULT_SPEC
        }.map { it.key }
      leftToGrpc.toSet() shouldBe grpcDefaults.keys

      ProxyOptions.GRPC_HANDSHAKE_TIMEOUT_SECS.toString() shouldBe grpcDefaults["proxy.grpc.handshakeTimeoutSecs"]
      ProxyOptions.GRPC_PERMIT_KEEPALIVE_TIME_SECS.toString() shouldBe
        grpcDefaults["proxy.grpc.permitKeepAliveTimeSecs"]
      declares("agent.grpc.keepAliveTimeSecs", "7200") shouldBe false
      declares("proxy.grpc.keepAliveTimeSecs", "7200") shouldBe true
    }
  }

  companion object {
    private const val REFERENCE_CONFIG = "config/config.conf"

    // A dotted proxy. or agent. path, optionally followed by "= value".
    private val CONFIG_KEY = Regex("""((?:proxy|agent)(?:\.[A-Za-z][A-Za-z0-9]*)+)(?:\s*=.*)?""")

    // A tscfg spec, "long | -1": a type, then the default
    private val TSCFG_SPEC = Regex("""\w+ \| (.*)""")

    // The default of a setting the reference config leaves to gRPC
    private const val GRPC_DEFAULT_SPEC = "-1"

    // How the pages give a gRPC limit that's off
    private const val NO_LIMIT = "INT_MAX"

    // A cell that starts with a linked code span, as [`agent.scrapeTimeoutSecs`](../cli-reference.md#…)<br>`--timeout`.
    private val LINKED_KEY = Regex("""^\[`([^`]+)`]\(""")

    // Spans shaped like a key that aren't one, on any page: agent.conf is the file the pages have you write the agent's
    // config in.
    private val NOT_KEYS = setOf("agent.conf")

    // Spans shaped like a key that aren't one, on the page named. Getting Started's Helm tab and the Kubernetes Demo's
    // Helm installs set the prometheus-agent chart's proxy.hostname value (charts/prometheus-agent/values.yaml), which
    // the chart passes to the agent as PROXY_HOSTNAME; the agent's own key is agent.proxy.hostname.
    private val NOT_KEYS_ON_PAGE =
      mapOf(
        "getting-started.md" to setOf("proxy.hostname"),
        "kubernetes-demo.md" to setOf("proxy.hostname"),
      )

    // Keys whose documented default on the page named is the effective one rather than the declared one: an empty
    // logLevel leaves the level the standalone proxy and agent's logback.xml sets, info, which the CLI reference gives.
    // The Embedded Agent page gives the declared one, since an embedded agent's loggers follow its application's.
    private val NOT_CONFIG_DEFAULTS_ON_PAGE = mapOf("cli-reference.md" to setOf("proxy.logLevel", "agent.logLevel"))
  }
}
