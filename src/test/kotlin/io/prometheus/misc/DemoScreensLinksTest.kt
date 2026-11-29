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
import com.typesafe.config.ConfigResolveOptions
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeEmpty
import io.prometheus.proxy.dashboard.Screen
import java.io.File

// Each demo whose tour runs in its proxy's screens page links into it, /screens#<link>, from its demo.sh, README, and
// docs page, and the page shows the screens the demo's proxy config lists, and, with its agentScreens on, a tab for
// each connected agent, which a link names by the agent's name (Screen.aliasOf). A link the page can't follow opens the
// proxy's tab instead, without a word, so a screen renamed in the config, an agent renamed, or a link mistyped, would
// send the reader to the wrong screen. Each link must parse as the page parses it (the spec's Links section) and name
// only the proxy's tab, the grid, a screen the config lists, or an agent the demo runs; and each screen must follow its
// port and allow framing.
class DemoScreensLinksTest : StringSpec() {
  // A demo whose tour runs in a screens page: its directory, the proxy config (in the directory) that lists the
  // screens, its docs page, the page's address at the default port, the compose service of the proxy that serves it,
  // or null for the Kubernetes demo's, which the proxy chart runs, for a demo that stops that proxy, the stretches of
  // its files read while it's down, and the agents its links name, whose tabs come through the proxy (agentScreens),
  // each with where its name is set. An agent named at run time, a pod's or a container's, has none: its demo.sh
  // builds its link with printf, which this spec doesn't read.
  private data class ScreensDemo(
    val dir: String,
    val config: String,
    val page: String,
    val pageUrl: String,
    val proxyService: String?,
    val proxyDown: List<ProxyDown> = emptyList(),
    val agents: List<AgentName> = emptyList(),
  ) {
    // A link in the README or docs page, which give the page's address at the default port.
    val docsLink = Regex(Regex.escape(pageUrl) + LINK_TAIL)
  }

  // A stretch of one of a demo's files that runs, or is read, while the page's proxy is stopped: in [file], after each
  // of [after] in turn, up to [before]. It gives no link into the page, and [directUrl], a screen's own address, unless
  // that's null, for a stretch that gives no address at all.
  private data class ProxyDown(
    val file: String,
    val after: List<String>,
    val before: String,
    val directUrl: String?,
  )

  // An agent a demo's links name: its [name], set in each of [sources]' files (in the demo's directory), each holding
  // its snippet.
  private data class AgentName(
    val name: String,
    val sources: Map<String, String>,
  )

  // A demo's proxy config, resolved without the environment, the standby's include of proxy.conf followed.
  private fun ScreensDemo.proxyConfig() =
    ConfigFactory.parseFile(File(dir, config)).resolve(ConfigResolveOptions.defaults().setUseSystemEnvironment(false))

  // Whether the demo's proxy shows each connected agent's dashboard in a tab of its own.
  private val ScreensDemo.agentScreens: Boolean
    get() = proxyConfig().let { it.hasPath(AGENT_SCREENS_KEY) && it.getBoolean(AGENT_SCREENS_KEY) }

  // A demo's screen entries, from its config, read without the environment, as each url is a default overridden by
  // ${?…}, unless [values] sets a variable.
  private fun ScreensDemo.entries(values: Map<String, String> = emptyMap()): List<Screen.Entry> {
    val config =
      ConfigFactory
        .parseFile(File(dir, config))
        .withFallback(ConfigFactory.parseMap(values))
        .resolve(ConfigResolveOptions.defaults().setUseSystemEnvironment(false))
    return config.getConfigList(SCREENS_KEY).map {
      Screen.Entry(
        name = it.getString("name"),
        url = if (it.hasPath("url")) it.getString("url") else "",
        start = if (it.hasPath("start")) it.getString("start") else "",
      )
    }
  }

  // Each demo's screens' ids, checked as the proxy checks them at startup, so a url, start, or id the page can't use
  // fails here too.
  private val screenIds: Map<ScreensDemo, Set<String>> by lazy {
    DEMOS.associateWith { demo -> Screen.parseAll(demo.entries()).map { it.id }.toSet() }
  }

  // The ids a link names the demo's agents' tabs by, with its agentScreens on.
  private val agentIds: Map<ScreensDemo, Set<String>> by lazy {
    DEMOS.associateWith { demo ->
      if (demo.agentScreens) demo.agents.map { Screen.aliasOf(it.name) }.toSet() else emptySet()
    }
  }

  private fun ScreensDemo.isScreen(id: String) =
    id == Screen.PROXY_ID || id in screenIds.getValue(this) || id in agentIds.getValue(this)

  // A link's panes, split as the page splits them (screens.js's splitPanes): at the first + that a screen's id
  // follows, alone or before its path, since a + elsewhere is part of a pane's query.
  private fun ScreensDemo.panes(link: String): List<String> {
    var at = link.indexOf('+')
    while (at >= 0) {
      val rest = link.substring(at + 1)
      if (isScreen(rest.substringBefore('/'))) return listOf(link.substring(0, at), rest)
      at = link.indexOf('+', at + 1)
    }
    return listOf(link)
  }

  // Each of a demo's files that link into the page, by name: its text, and the pattern its links match. demo.sh names
  // the page $SCREENS_URL, and the docs give its address at the default port.
  private fun ScreensDemo.linkFiles(): Map<String, Pair<String, Regex>> =
    mapOf(
      "$dir/demo.sh" to (File(dir, "demo.sh").readText() to SCRIPT_LINK),
      "$dir/README.md" to (File(dir, "README.md").readText() to docsLink),
      page to (File(page).readText() to docsLink),
    )

  // Each of a demo's files' links, the text after /screens#.
  private fun ScreensDemo.links(): Map<String, List<String>> =
    linkFiles().mapValues { (_, file) ->
      val (text, pattern) = file
      pattern.findAll(text).map { it.groupValues[1] }.toList()
    }

  // The links [pattern] finds in [text] with a ) or ] right after them, each with its bracket: a link stops before a
  // bracket, so the punctuation check can't see one, though a terminal takes it as part of the address. A Markdown
  // link's own ), after its ](, ends the link's target, not its sentence.
  private fun bracketsAfter(
    text: String,
    pattern: Regex,
  ): List<String> =
    pattern
      .findAll(text)
      .mapNotNull { link ->
        val next = text.getOrNull(link.range.last + 1)
        val markdownTarget = text.regionMatches(link.range.first - 2, "](", 0, 2)
        if (next == ']' || (next == ')' && !markdownTarget)) "#${link.groupValues[1]}$next" else null
      }.toList()

  // Whether a compose service's block sets GF_SECURITY_ALLOW_EMBEDDING to "true", on a line that isn't a comment.
  private fun allowsEmbedding(service: String) = ALLOW_EMBEDDING.containsMatchIn(service)

  // Why the page can't follow [link], or null when it can: all, <id>, <id>/<path>, or two of those joined by +.
  private fun ScreensDemo.problem(link: String): String? {
    if (link == Screen.ALL_ID) return null
    val unknown = panes(link).map { it.substringBefore('/') }.filterNot { isScreen(it) }
    return if (unknown.isEmpty()) null else "no screen or agent ${unknown.joinToString()} in $config"
  }

  // A service's block in the demo's compose file, from its line to the next at its indent or less, read by indent as
  // the other specs read compose files.
  private fun ScreensDemo.composeService(service: String): String {
    val lines = File(dir, COMPOSE).readLines()
    val start = lines.indexOf("  $service:")
    if (start < 0) return ""
    val rest = lines.drop(start + 1)
    val end =
      rest.indexOfFirst { line ->
        val text = line.trimStart()
        text.isNotEmpty() && !text.startsWith("#") && line.length - text.length <= 2
      }
    return (if (end < 0) rest else rest.take(end)).joinToString("\n")
  }

  // The page's proxy's environment, a line "NAME: value" for each variable, with each port variable in a value written
  // ${VARIABLE:-default}: compose's, for the proxy's service, or, for the Kubernetes demo's proxy, the env values
  // demo.sh gives the proxy chart, each shell variable in them replaced by what the script sets it to.
  private fun ScreensDemo.proxyEnvironment(): String {
    if (proxyService != null) return composeService(proxyService)
    val script = File(dir, "demo.sh").readText()
    val values = CHART_ENV_VALUE.findAll(script).associate { it.groupValues[1] to it.groupValues[2] }
    return CHART_ENV_NAME.findAll(script).joinToString("\n") { name ->
      "  ${name.groupValues[2]}: ${expanded(script, values[name.groupValues[1]].orEmpty())}"
    }
  }

  // [text] with each $NAME or ${NAME} in it replaced by what [script] sets NAME to, in turn, until only the
  // ${VARIABLE:-default} a port is read from are left, a cluster_port call's default being its last argument.
  private fun expanded(
    script: String,
    text: String,
  ): String =
    SHELL_VARIABLE.replace(text) { match ->
      val name = match.groupValues[1].ifEmpty { match.groupValues[2] }
      val assigned = Regex("""(?m)^${Regex.escape(name)}="(.*)"$""").find(script)?.groupValues?.get(1)
      if (assigned == null) {
        match.value
      } else {
        CLUSTER_PORT.find(assigned)?.let { "\${${it.groupValues[1]}:-${it.groupValues[2]}}" }
          ?: expanded(script, assigned)
      }
    }

  // Whether the demo publishes a port on the host from [variable]: compose's 127.0.0.1:${variable:-<port>}:, or, for
  // the Kubernetes demo, a kind node's hostPort whose comment names it, or demo.sh's port-forward to a port it sets.
  private fun ScreensDemo.publishes(variable: String): Boolean {
    if (proxyService != null) return published(variable).containsMatchIn(File(dir, COMPOSE).readText())
    val kind = File(dir, "kind").listFiles().orEmpty().joinToString("\n") { it.readText() }
    if (Regex("""hostPort: \d+ +# ${Regex.escape(variable)}\b""").containsMatchIn(kind)) return true
    val script = File(dir, "demo.sh").readText()
    return Regex("""(?m)^([A-Z_]+)="\$\{${Regex.escape(variable)}:-\d+}"$""").findAll(script).any { port ->
      Regex("""port-forward [^;\n]*(\\\n[^;\n]*)?"\$${port.groupValues[1]}:""").containsMatchIn(script)
    }
  }

  // The configs under demos/*/config that list screens, read as entries reads them, without the environment.
  private val configsListingScreens: List<String> by lazy {
    File("demos")
      .listFiles()
      .orEmpty()
      .flatMap { demo -> File(demo, "config").listFiles { file -> file.extension == "conf" }.orEmpty().toList() }
      .filter { file ->
        ConfigFactory
          .parseFile(file)
          .resolve(ConfigResolveOptions.defaults().setUseSystemEnvironment(false))
          .hasPath(SCREENS_KEY)
      }.map { it.invariantSeparatorsPath }
      .sorted()
  }

  init {
    "each demo's proxy config should list its screens" {
      DEMOS.forEach { demo -> withClue(demo.dir) { screenIds.getValue(demo).shouldNotBeEmpty() } }
    }

    // A config that lists screens but isn't one of DEMOS' would go unchecked, its links, its screens' ports, and the
    // stretches its proxy is down included, as a demo moved onto the screens page and left out of DEMOS would.
    "every demo config that lists screens should be one this spec checks" {
      configsListingScreens.shouldNotBeEmpty()
      configsListingScreens shouldBe DEMOS.map { "${it.dir}/${it.config}" }.sorted()
    }

    // As the page splits a link, so a + in a pane's query, as a search for "agent rogue" writes it, isn't a second
    // pane.
    "a link should split into panes only at a + that a screen's id follows" {
      BASICS.panes("proxy/paths?problems=1+grafana") shouldBe ["proxy/paths?problems=1", "grafana"]
      BASICS.panes("proxy/activity?q=agent+rogue") shouldBe ["proxy/activity?q=agent+rogue"]
      BASICS.panes("agent-east+grafana/d/x?var=a+b") shouldBe ["agent-east", "grafana/d/x?var=a+b"]
    }

    "each of a demo's files should link into the screens page" {
      DEMOS.forEach { demo ->
        demo.links().forEach { (file, found) -> withClue(file) { found.shouldNotBeEmpty() } }
      }
    }

    // Every demo's proxy shows its agents' dashboards through their connections, rather than each listed by hand.
    "each demo's proxy should show its agents' dashboards (agentScreens)" {
      DEMOS.filterNot { it.agentScreens }.map { it.dir }.shouldBeEmpty()
    }

    // A link names an agent's tab by the agent's name, so each name a demo's links use must be the one the demo gives
    // its agent, and give an alias: one renamed where it's set fails here, not in a reader's browser.
    "each agent a demo's links name should be named so where the demo sets its name" {
      DEMOS
        .flatMap { demo ->
          demo.agents.flatMap { agent ->
            val noAlias = if (Screen.aliasOf(agent.name).isEmpty()) listOf("${agent.name}: no alias") else emptyList()
            noAlias +
              agent.sources.mapNotNull { (file, snippet) ->
                if (snippet in File(demo.dir, file).readText()) null else "${demo.dir}/$file lacks $snippet"
              }
          }
        }.shouldBeEmpty()
    }

    "every link into the screens page should name the proxy's tab, the grid, or a screen the config lists" {
      DEMOS
        .flatMap { demo ->
          demo.links().flatMap { (file, found) ->
            found.mapNotNull { link -> demo.problem(link)?.let { "$file: #$link: $it" } }
          }
        }.shouldBeEmpty()
    }

    // make open, and ./demo.sh open, open the screens page, so ./demo.sh help says so, as the Makefile's help does.
    "each demo's help should say open opens the screens page" {
      DEMOS.forEach { demo ->
        withClue(demo.dir) {
          val open = File(demo.dir, "demo.sh").readLines().firstOrNull { it.trimStart().startsWith("open ") }.orEmpty()
          open shouldContain "screens page"
        }
      }
    }

    // A terminal takes a URL to the next space, and a step's text is one paragraph, so a comma or period after a link
    // becomes part of the address the reader opens: a link ends its sentence's text, unpunctuated. A comma after a
    // link that names one screen, as #a+b, got by, since the page read it as part of the second pane's id and showed
    // the first pane alone.
    "no link into the screens page should end in punctuation" {
      DEMOS
        .flatMap { demo ->
          demo.links().flatMap { (file, found) -> found.filter { it.last() in ",.;:" }.map { "$file: #$it" } }
        }.shouldBeEmpty()
    }

    "a link followed by a bracket should be found, but not a Markdown link's own )" {
      bracketsAfter("(see \${SCREENS_URL}#grafana) and \$SCREENS_URL#proxy]", SCRIPT_LINK) shouldBe
        ["#grafana)", "#proxy]"]
      bracketsAfter("(<http://localhost:8094/screens#grafana>)", BASICS.docsLink).shouldBeEmpty()
      bracketsAfter("[Grafana](http://localhost:8094/screens#grafana)", BASICS.docsLink).shouldBeEmpty()
    }

    "no link into the screens page should be followed by a bracket" {
      DEMOS
        .flatMap { demo ->
          demo.linkFiles().flatMap { (file, contents) ->
            val (text, pattern) = contents
            bracketsAfter(text, pattern).map { "$file: $it" }
          }
        }.shouldBeEmpty()
    }

    // make up prints the screens page's address, which holds the demo's other URLs, so its README and docs page say
    // so, as the repository's README does for the demo it starts.
    "each demo's README and docs page should say make up prints the screens page's URL" {
      DEMOS.forEach { demo ->
        val makeUp = Regex("""cd prometheus-proxy/${Regex.escape(demo.dir)}\nmake up +#([^\n]*)""")
        mapOf("${demo.dir}/README.md" to true, demo.page to true, "README.md" to false).forEach { (file, required) ->
          withClue(file) {
            val comments = makeUp.findAll(File(file).readText()).map { it.groupValues[1] }.toList()
            if (required) comments.shouldNotBeEmpty()
            comments.filterNot { "screens page's URL" in it }.shouldBeEmpty()
          }
        }
      }
    }

    // The page is the proxy's, so a link into it while the proxy is down opens only the browser's connection error,
    // where the demo means to show that a screen's own dashboard keeps answering.
    "while the page's proxy is down, the demo should point at a screen's own URL, not the page" {
      DEMOS.flatMap { it.proxyDown }.forEach { down ->
        withClue("${down.file} after ${down.after.last().trim()}") {
          val stretch =
            down.after
              .fold(File(down.file).readText()) { text, marker ->
                text.substringAfter(marker, missingDelimiterValue = "")
              }
              .substringBefore(down.before)
          stretch.shouldNotBeEmpty()
          listOf("SCREENS_URL" in stretch, "/screens#" in stretch) shouldBe listOf(false, false)
          down.directUrl?.let { stretch shouldContain it }
        }
      }
    }

    // So each demo shows the reader every way a link opens the page.
    "each demo's links should include a screen, a screen's view, and two screens side by side" {
      DEMOS.forEach { demo ->
        withClue(demo.dir) {
          val all = demo.links().values.flatten()
          listOf(
            all.any { '/' !in it && '+' !in it && it != Screen.ALL_ID },
            all.any { '/' in it && '+' !in it },
            all.any { '+' in it },
          ) shouldBe listOf(true, true, true)
        }
      }
    }

    // A screen's url is its default port's, and the page's proxy is given the url a moved port makes, as ${?NAME}, by
    // compose, or by demo.sh through the proxy chart's env, so a port moved with a *_PORT variable moves its tab too.
    // Each ${?NAME} in the config is set to a marker, so each url says which variable it reads. The value given, its
    // ports at their defaults, must be the screen's url, and each port variable in it one that publishes a port: a
    // screen with no override, a variable the proxy isn't given, or one that names another screen's port, as a slip
    // among the near-identical lines would, leaves the tab behind.
    "every screen should follow its port: the page's proxy is given each url, from a port the demo publishes" {
      DEMOS.forEach { demo ->
        withClue(demo.dir) {
          val names = OPTIONAL.findAll(File(demo.dir, demo.config).readText()).map { it.groupValues[1] }.toSet()
          val urls = demo.entries(names.associateWith { "$MARKER$it" }).associate { it.name to it.url }
          urls.filterValues { !it.startsWith(MARKER) }.keys.shouldBeEmpty()
          val defaults = demo.entries().associate { it.name to it.url }
          val environment = demo.proxyEnvironment()
          urls
            .mapNotNull { (screen, marked) ->
              val name = marked.removePrefix(MARKER)
              val value =
                Regex("""(?m)^\s+${Regex.escape(name)}:\s*(\S+)""").find(environment)?.groupValues?.get(1)
                  ?: return@mapNotNull "$screen: ${demo.proxyService ?: "the proxy chart"} isn't given $name"
              val ports = PORT_DEFAULT.findAll(value).map { it.groupValues[1] }.toList()
              val atDefaults = PORT_DEFAULT.replace(value) { it.groupValues[2] }
              when {
                atDefaults != defaults[screen] -> {
                  "$screen: $name is $atDefaults at its defaults, not ${defaults[screen]}"
                }

                ports.isEmpty() -> {
                  "$screen: $name names no port variable"
                }

                ports.any { !demo.publishes(it) } -> {
                  "$screen: $name's port isn't one the demo publishes"
                }

                else -> {
                  null
                }
              }
            }.shouldBeEmpty()
        }
      }
    }

    "the Grafana framing check should take a line that sets it, not one commented out" {
      allowsEmbedding("""      GF_SECURITY_ALLOW_EMBEDDING: "true"""") shouldBe true
      allowsEmbedding("""      GF_SECURITY_ALLOW_EMBEDDING: "true"  # for the screens page""") shouldBe true
      allowsEmbedding("""      # GF_SECURITY_ALLOW_EMBEDDING: "true"""") shouldBe false
      allowsEmbedding("""      #GF_SECURITY_ALLOW_EMBEDDING: "true"""") shouldBe false
    }

    // Grafana refuses framing unless told, and the page can't tell a frame it refused from an empty one.
    "a demo whose page lists Grafana should let Grafana be framed" {
      DEMOS.filter { "grafana" in screenIds.getValue(it) }.forEach { demo ->
        withClue(demo.dir) { allowsEmbedding(demo.composeService("grafana")) shouldBe true }
      }
    }
  }

  private companion object {
    const val COMPOSE = "docker/compose.yml"
    const val SCREENS_KEY = "proxy.dashboard.screens"
    const val AGENT_SCREENS_KEY = "proxy.dashboard.agentScreens"

    // What each ${?NAME} is set to while checking which variable a screen's url reads.
    const val MARKER = "marker:"

    // A link runs to the next space, quote, or bracket, as the demo's URLs end unpunctuated.
    const val LINK_TAIL = """#([^\s"'`)\]<>\\]+)"""
    val SCRIPT_LINK = Regex("""\$\{?SCREENS_URL}?$LINK_TAIL""")

    // GF_SECURITY_ALLOW_EMBEDDING: "true" as a line of its own, which may end in a comment, but not start with one.
    val ALLOW_EMBEDDING = Regex("""(?m)^\s+GF_SECURITY_ALLOW_EMBEDDING: "true"(\s+#.*)?$""")
    val OPTIONAL = Regex("""\$\{\?([A-Za-z0-9_]+)}""")

    // A compose variable with its default, ${NAME:-default}.
    val PORT_DEFAULT = Regex("""\$\{([A-Z0-9_]+):-([^}]*)}""")

    // A port compose publishes on the host from [variable]: "127.0.0.1:${variable:-<port>}:<port in the container>".
    fun published(variable: String) = Regex("""127\.0\.0\.1:\$\{${Regex.escape(variable)}:-\d+}:""")

    // The Kubernetes demo's env values for the proxy chart, each "env[<i>].name=<NAME>" and "env[<i>].value=<value>"
    // in demo.sh; a port demo.sh reads with cluster_port "${VARIABLE:-}" <NodePort> <default>; and a shell variable,
    // $NAME or ${NAME}, but not ${NAME:-default}.
    val CHART_ENV_NAME = Regex("""env\[(\d+)]\.name=([A-Za-z0-9_]+)""")
    val CHART_ENV_VALUE = Regex("""env\[(\d+)]\.value=([^"\s]+)""")
    val CLUSTER_PORT = Regex("""cluster_port "\$\{([A-Za-z0-9_]+):-}" \d+ (\d+)""")
    val SHELL_VARIABLE = Regex("""\$(?:([A-Za-z_][A-Za-z0-9_]*)|\{([A-Za-z_][A-Za-z0-9_]*)})""")

    val BASICS =
      ScreensDemo(
        dir = "demos/basics",
        config = "config/proxy.conf",
        page = "website/prometheus-proxy/docs/basics-demo.md",
        pageUrl = "http://localhost:8094/screens",
        proxyService = "proxy",
        proxyDown =
          listOf(
            ProxyDown(
              file = "demos/basics/demo.sh",
              after = listOf("\n  proxy-down)"),
              before = "\n    ;;",
              directUrl = "\$EAST_DASHBOARD_URL/connection",
            ),
            ProxyDown(
              file = "website/prometheus-proxy/docs/basics-demo.md",
              after = listOf("With the proxy stopped"),
              before = "\n\n",
              directUrl = "http://localhost:8095/dashboard/connection",
            ),
          ),
        agents =
          listOf("agent-east", "agent-west-1", "agent-west-2", "agent-rogue").map { name ->
            AgentName(name, mapOf("config/$name.conf" to "name = \"$name\""))
          } + AgentName("agent-east-copy", mapOf("config/agent-duplicate.conf" to "name = \"agent-east-copy\"")),
      )

    // The network demo's page is the standby's, which no part of its tour stops; proxy-down stops it only when it's
    // given the standby, in its else branch, which points at the primary's own dashboard.
    val NETWORK =
      ScreensDemo(
        dir = "demos/network",
        config = "config/proxy-standby.conf",
        page = "website/prometheus-proxy/docs/network-demo.md",
        pageUrl = "http://localhost:8195/screens",
        proxyService = "proxy-standby",
        proxyDown =
          listOf(
            ProxyDown(
              file = "demos/network/demo.sh",
              after = listOf("\n  proxy-down)", "\n    else\n"),
              before = "\n    ;;",
              directUrl = "\$DASHBOARD_URL",
            ),
          ),
        // Its links name the agents' listed screens, which proxy-standby.conf keeps, but the agents' tabs through the
        // standby, once they fail over, answer to the same names.
        agents =
          listOf("agent-hq", "agent-branch").map { name ->
            AgentName(name, mapOf("config/$name.conf" to "name = \"$name\""))
          },
      )

    // The Ktor demo's page is the proxy's, which part 6 of its tour stops.
    val KTOR =
      ScreensDemo(
        dir = "demos/ktor",
        config = "config/proxy.conf",
        page = "website/prometheus-proxy/docs/ktor-demo.md",
        pageUrl = "http://localhost:8394/screens",
        proxyService = "proxy",
        proxyDown =
          listOf(
            ProxyDown(
              file = "demos/ktor/demo.sh",
              after = listOf("\n  proxy-stop)"),
              before = "\n    ;;",
              directUrl = "\$AGENT_DASHBOARD_URL/connection",
            ),
            // Part 6 of the tour, from its proxy-stop to its proxy-start.
            ProxyDown(
              file = "demos/ktor/demo.sh",
              after = listOf("\n  if part 6 ", "-- proxy-stop"),
              before = "-- proxy-start",
              directUrl = "\$AGENT_ADMIN_URL/debug",
            ),
            ProxyDown(
              file = "demos/ktor/README.md",
              after = listOf("### 6. The Proxy Goes Away"),
              before = "Once the proxy is back, the agent reconnects",
              directUrl = "http://localhost:8393/debug",
            ),
            ProxyDown(
              file = "website/prometheus-proxy/docs/ktor-demo.md",
              after = listOf("## The Proxy Goes Away"),
              before = "`./demo.sh proxy-start`",
              directUrl = "http://localhost:8395/dashboard/connection",
            ),
          ),
        // Each version's agent is named after the app's version, which compose gives each container.
        agents =
          listOf("1.0", "1.1").map { version ->
            AgentName(
              "coffee-shop-$version",
              mapOf(
                "app/src/main/kotlin/coffeeshop/PrometheusAgent.kt" to "name = \"coffee-shop-\$appVersion\"",
                COMPOSE to "APP_VERSION: \"$version\"",
              ),
            )
          },
      )

    // The nginx demo's page is the proxy's. keepalive and reset recreate the proxy, but wait for its dashboard before
    // they go on, so no step is read while it's down.
    val NGINX =
      ScreensDemo(
        dir = "demos/nginx",
        config = "config/proxy.conf",
        page = "website/prometheus-proxy/docs/nginx-demo.md",
        pageUrl = "http://localhost:8594/screens",
        proxyService = "proxy",
        agents = [AgentName("agent-current", mapOf("config/agent-current.conf" to "name = \"agent-current\""))],
      )

    // The plain Kotlin demo's page is the proxy's, which no part of its tour stops.
    val PLAIN_KOTLIN =
      ScreensDemo(
        dir = "demos/plain-kotlin",
        config = "config/proxy.conf",
        page = "website/prometheus-proxy/docs/plain-kotlin-demo.md",
        pageUrl = "http://localhost:8694/screens",
        proxyService = "proxy",
      )

    // The Spring Boot demo's page is the proxy's, which part 4 of its tour stops. The tour gives no address while
    // it's down: the agent's own dashboard, open in a browser tab from the step before, keeps answering there.
    val SPRING_BOOT =
      ScreensDemo(
        dir = "demos/spring-boot",
        config = "config/proxy.conf",
        page = "website/prometheus-proxy/docs/spring-boot-demo.md",
        pageUrl = "http://localhost:8494/screens",
        proxyService = "proxy",
        proxyDown =
          listOf(
            ProxyDown(
              file = "demos/spring-boot/demo.sh",
              after = listOf("\n  proxy-stop)"),
              before = "\n    ;;",
              directUrl = "\$AGENT_DASHBOARD_URL/connection",
            ),
            // Part 4 of the tour, from its proxy-stop to its proxy-start.
            ProxyDown(
              file = "demos/spring-boot/demo.sh",
              after = listOf("\n  if part 4 ", "-- proxy-stop"),
              before = "-- proxy-start",
              directUrl = null,
            ),
            ProxyDown(
              file = "demos/spring-boot/README.md",
              after = listOf("### 4. The Proxy Goes Away", "`./demo.sh proxy-stop` stops the proxy"),
              before = "`./demo.sh proxy-start`",
              directUrl = "http://localhost:8495/dashboard/connection",
            ),
            ProxyDown(
              file = "website/prometheus-proxy/docs/spring-boot-demo.md",
              after = listOf("## The Agent's Dashboard", "`./demo.sh proxy-stop` stops the proxy"),
              before = "`./demo.sh proxy-start`",
              directUrl = "http://localhost:8495/dashboard/connection",
            ),
          ),
        // The starter names the agent after the app, its spring.application.name, and the build's version.
        agents =
          [
            AgentName(
              "roastery-1.0",
              mapOf(
                "app/src/main/resources/application.yml" to "name: roastery",
                "app/pom.xml" to "<artifactId>roastery</artifactId>\n  <version>1.0</version>",
              ),
            ),
          ],
      )

    // The Kubernetes demo's page is the proxy's, which the proxy chart runs, and no part of its tour stops; demo.sh
    // gives it each screen's url through the chart's env.
    val KUBERNETES =
      ScreensDemo(
        dir = "demos/kubernetes",
        config = "config/proxy.conf",
        page = "website/prometheus-proxy/docs/kubernetes-demo.md",
        pageUrl = "http://localhost:8294/screens",
        proxyService = null,
      )

    val DEMOS = listOf(BASICS, NETWORK, KTOR, NGINX, PLAIN_KOTLIN, SPRING_BOOT, KUBERNETES)
  }
}
