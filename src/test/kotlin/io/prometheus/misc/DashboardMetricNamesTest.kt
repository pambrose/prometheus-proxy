@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.prometheus.agent.AgentMetrics
import io.prometheus.agent.AgentPathManager.Companion.RETRYABLE_CAUSES
import io.prometheus.common.MetricBuilders.REJECTION_CAUSES
import io.prometheus.common.MetricBuilders.SCRAPE_LATENCY_BUCKETS
import io.prometheus.common.MetricBuilders.metricLabel
import io.prometheus.common.Utils.toJsonElement
import io.prometheus.common.mockAgentForMetrics
import io.prometheus.common.mockProxyForMetrics
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.metrics.model.snapshots.CounterSnapshot
import io.prometheus.metrics.model.snapshots.HistogramSnapshot
import io.prometheus.metrics.model.snapshots.MetricSnapshot
import io.prometheus.proxy.ProxyFailure
import io.prometheus.proxy.ProxyMetrics
import io.prometheus.proxy.ScrapeDispatch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.io.File

// The Grafana dashboards, the alert rules and the PromQL in the docs must query series the proxy and agent expose, and
// the website must name them. A counter is exposed only with a _total suffix, so a query for the bare name matches
// nothing and a panel or alert silently shows no data.
class DashboardMetricNamesTest : StringSpec() {
  // The proxy's and agent's metrics, built before the spec and closed after it. Each joins the collectors every proxy
  // or agent in the JVM shares, so one left open would keep them registered, and counted, for the rest of the JVM.
  private val openMetrics = mutableListOf<AutoCloseable>()

  // The proxy's and agent's metrics, as a scrape of the default registry reports them.
  private val snapshots by lazy { PrometheusRegistry.defaultRegistry.scrape().toList() }

  // The series names those metrics expose, plus the up series Prometheus records for every scrape target.
  private val exposed by lazy { snapshots.flatMap(::exposedNames).toSet() + "up" }

  // The series that carry a launch_id: a proxy's or agent's start begins new ones, and its stop ends them.
  private val perLaunch by lazy {
    snapshots
      .filter { snapshot -> snapshot.dataPoints.any { it.labels.contains(AgentMetrics.LAUNCH_ID) } }
      .flatMap(::exposedNames)
      .toSet()
  }

  // The names a metric's series are exposed by.
  private fun exposedNames(snapshot: MetricSnapshot): List<String> {
    val name = snapshot.metadata.name
    return when (snapshot) {
      is CounterSnapshot -> ["${name}_total"]
      is HistogramSnapshot -> ["${name}_bucket", "${name}_count", "${name}_sum"]
      else -> [name]
    }
  }

  // The series a page's prose may name: every exposed series, and a histogram's family name, which the pages use for
  // the histogram as a whole. A counter's bare name is not one, since it is exposed only with _total.
  private val documented by lazy {
    exposed + snapshots.filterIsInstance<HistogramSnapshot>().map { it.metadata.name }
  }

  // The name the docs and the changelog give each exposed series, a histogram's being its family's, by either name.
  private val documentedNames by lazy {
    snapshots.flatMap { snapshot ->
      val family = snapshot.metadata.name
      if (snapshot is HistogramSnapshot)
        (exposedNames(snapshot) + family).map { it to family }
      else
        exposedNames(snapshot).map { it to it }
    }.toMap()
  }

  // The changelog's sections, newest first, by version, or Unreleased.
  private val changelog by lazy {
    File("CHANGELOG.md").readText().split(CHANGELOG_SECTION).drop(1).associateBy { it.substringBefore(']') }
  }

  // The section of the changelog each series came in, the oldest that names it, by its place there.
  private val arrivals by lazy {
    changelog.values.flatMapIndexed { index, text -> METRIC_NAME.findAll(text).map { it.value to index } }.toMap()
  }

  // The proxy's and agent's series that a demo's files, and its page on the docs site, name.
  private fun seriesOf(demo: File): Set<String> =
    demo.walkTopDown()
      .onEnter { it.name !in BUILD_DIRS }
      .filter { it.isFile }
      .plus(requireNotNull(WebsitePages.page("${demo.name}-demo")) { "The docs site has no page for ${demo.name}" })
      .flatMap { file -> METRIC_NAME.findAll(file.readText()).mapNotNull { documentedNames[it.value] } }
      .toSet()

  // A name ending in * stands for the series that start with the rest of it, and must match at least one.
  private fun isDocumented(name: String) =
    if (name.endsWith("*")) documented.any { it.startsWith(name.removeSuffix("*")) } else name in documented

  // The proxy and agent series an inline code span names. Label matchers are removed first, so a type="..." value is
  // not read as a series.
  private fun seriesNamedIn(code: String): List<String> =
    PROSE_SERIES.findAll(code.replace(MATCHERS, "")).map { it.value }.filterNot { it in NOT_SERIES }.toList()

  // Every "expr" value in a Grafana dashboard.
  private fun dashboardExprs(json: String): List<String> = exprs(json.toJsonElement())

  // Each query of a dashboard's panels that show one value per series (stats, gauges, tables and the like), with its
  // panel's title.
  private fun reducingTargets(json: String): List<Pair<String, JsonObject>> =
    panels(json.toJsonElement())
      .filter { panel -> (panel["type"] as? JsonPrimitive)?.content in REDUCING_PANELS }
      .flatMap { panel ->
        val title = (panel["title"] as? JsonPrimitive)?.content.orEmpty()
        (panel["targets"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map { title to it }
      }

  // A dashboard's panels, and those of its rows.
  private fun panels(element: JsonElement): List<JsonObject> =
    ((element as? JsonObject)?.get("panels") as? JsonArray)
      .orEmpty()
      .filterIsInstance<JsonObject>()
      .flatMap { [it] + panels(it) }

  // Whether a query adds its series up across launches: it aggregates them with no by clause naming launch_id, which
  // would keep each launch apart, or with a without clause naming it.
  private fun aggregatesLaunches(expr: String): Boolean =
    AGGREGATION.findAll(expr).any { match ->
      val (clause, labels) = match.destructured
      when (clause) {
        "by" -> AgentMetrics.LAUNCH_ID !in labels
        "without" -> AgentMetrics.LAUNCH_ID in labels
        else -> true
      }
    }

  // The labels a PromQL clause lists, such as `job, instance`.
  private fun labelNames(clause: String): Set<String> =
    clause.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()

  // Every selector (a metric name and its label matchers) in a dashboard's queries, for metrics named with prefix.
  private fun selectors(
    dashboard: String,
    prefix: String,
  ): List<String> =
    dashboardExprs(File(dashboard).readText())
      .map { it.replace(GROUPING, "") }
      .flatMap { expr -> SELECTOR.findAll(expr).map { it.value }.filter { it.startsWith(prefix) }.toList() }

  private fun exprs(element: JsonElement): List<String> =
    when (element) {
      is JsonObject -> {
        element.flatMap { (key, value) ->
          if (key == "expr" && value is JsonPrimitive) [value.content] else exprs(value)
        }
      }

      is JsonArray -> {
        element.flatMap { exprs(it) }
      }

      else -> {
        []
      }
    }

  // Every rule in a Prometheus rule file.
  private fun rules(yaml: String): List<YamlNode> =
    Yaml.default.parseToYamlNode(yaml)
      .field<YamlList>("groups")
      .items
      .flatMap { group -> group.field<YamlList>("rules").items }

  // The "expr" of every rule in a Prometheus rule file.
  private fun ruleExprs(yaml: String): List<String> = rules(yaml).map { rule -> rule.field<YamlScalar>("expr").content }

  // Each alert a Prometheus rule file has, by its name, with how long it waits and its severity.
  private fun alerts(file: String): List<Triple<String, String?, String>> =
    rules(File(file).readText()).map { rule ->
      Triple(
        rule.field<YamlScalar>("alert").content,
        (rule as YamlMap).getScalar("for")?.content,
        rule.field<YamlMap>("labels").field<YamlScalar>("severity").content,
      )
    }

  // Each match of [regex] in a query of the dashboards, the docs, the rules, and the demos, with its file and query.
  private fun inEveryQuery(regex: Regex): List<Triple<String, String, MatchResult>> =
    (sources + demoSources).flatMap { (file, extract) ->
      extract(File(file).readText()).flatMap { expr -> regex.findAll(expr).map { Triple(file, expr, it) } }
    }

  private inline fun <reified T : YamlNode> YamlNode.field(key: String): T =
    requireNotNull((this as YamlMap).get<T>(key)) { "missing $key in $this" }

  // The metric names a PromQL expression selects. Label names appear only inside {...} matchers and grouping
  // clauses, so both are removed first; agent_name, for one, is a label, not a metric.
  private fun metricNames(promql: String): Set<String> =
    promql
      .replace(MATCHERS, "")
      .replace(GROUPING, "")
      .let { stripped -> METRIC_NAME.findAll(stripped).map { it.value }.toSet() }

  // Each histogram a table row names, with the row's cell under a Buckets column, for the tables that have one.
  private fun bucketRanges(markdown: String): Map<String, String> {
    val ranges = mutableMapOf<String, String>()
    var header: List<String>? = null
    for (line in markdown.lines()) {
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
          val column = columns.indexOf("Buckets")
          if (column in cells.indices && cells.first().startsWith("`"))
            ranges[cells.first().trim('`')] = cells[column]
        }
      }
    }
    return ranges
  }

  // The bounds the "Latency buckets:" line in [text] lists, in seconds, or null when it has none. The metrics doc gives
  // them in seconds (`.005, ... 90` seconds), the website with units (5ms, ... 90s).
  private fun latencyBounds(text: String): List<Double>? =
    text
      .lines()
      .singleOrNull { it.startsWith(LATENCY_BOUNDS) }
      ?.substringAfter(LATENCY_BOUNDS)
      ?.substringBefore(" seconds")
      ?.replace("`", "")
      ?.split(",")
      ?.map(::seconds)

  // A bucket bound, such as 5ms, 2.5s, or a bare .005, in seconds.
  private fun seconds(bound: String): Double =
    bound.trim().let {
      if (it.endsWith("ms")) it.removeSuffix("ms").toDouble() / MILLIS_PER_SECOND else it.removeSuffix("s").toDouble()
    }

  // Each file with the queries it holds, extracted from its text.
  private val sources: Map<String, (String) -> List<String>> =
    mapOf(
      PROXY_DASHBOARD to ::dashboardExprs,
      AGENTS_DASHBOARD to ::dashboardExprs,
      MONITORING_SNIPPETS to SNIPPET::captures,
      METRICS_DOC to PROMQL_BLOCK::captures,
      ALERT_RULES to ::ruleExprs,
      HA_PAIR_RULES to ::ruleExprs,
    )

  private val demos = File(DEMOS_DIR).listFiles { file -> file.isDirectory }.orEmpty().sorted()

  // The demos' Grafana dashboards and Prometheus rule files, with the queries each holds: every demo's, found as the
  // demos are, so a new demo's are checked too. A demo's prometheus.yml is its Prometheus's config, not a rule file.
  private val demoSources: Map<String, (String) -> List<String>> =
    demos
      .flatMap { demo ->
        val dashboards = File(demo, DEMO_DASHBOARDS).listFiles { file -> file.extension == "json" }.orEmpty()
        val rules =
          File(demo, DEMO_PROMETHEUS).listFiles { file -> file.extension == "yml" && file.name != PROMETHEUS_CONFIG }
        dashboards.map { it to ::dashboardExprs } + rules.orEmpty().map { it to ::ruleExprs }
      }.associate { (file, extract) -> file.invariantSeparatorsPath to extract }
      .toSortedMap()

  init {
    beforeSpec {
      PrometheusRegistry.defaultRegistry.clear()
      openMetrics += ProxyMetrics(mockProxyForMetrics())
      openMetrics += AgentMetrics(mockAgentForMetrics())
    }

    // The shared collectors are unregistered only when the last proxy or agent holding them closes, so once this
    // spec's metrics are closed, none of the proxy's or agent's metrics is left in the registry it cleared.
    afterSpec {
      openMetrics.forEach { it.close() }
      openMetrics.clear()
      PrometheusRegistry.defaultRegistry
        .scrape { it.startsWith("proxy_") || it.startsWith("agent_") }
        .map { it.metadata.name }
        .shouldBeEmpty()
    }

    sources.forEach { (file, extract) ->
      "every proxy and agent series queried in $file should be exposed" {
        val queries = extract(File(file).readText())
        queries.shouldNotBeEmpty()
        val names = queries.associateWith(::metricNames)
        // Every query names a proxy or agent series, so a query the extractor mangled fails here instead of passing
        // as a query with nothing to check.
        names.filterValues { it.isEmpty() }.keys.shouldBeEmpty()
        names.values.flatten().filterNot { it in exposed }.distinct().shouldBeEmpty()
      }
    }

    // The demos' dashboards and alerts query their apps' series too, which aren't the proxy's or agent's to check, so
    // only their proxy and agent series are. A demo panel naming one that isn't exposed shows no data on the page the
    // demo's tour sends a reader to.
    demoSources.forEach { (file, extract) ->
      "every proxy and agent series queried in $file should be exposed" {
        val queries = extract(File(file).readText())
        // A file the extractor reads nothing from has nothing checked; one that queries only its app's series is fine
        queries.shouldNotBeEmpty()
        val names = queries.flatMap(::metricNames).filterNot { it == "up" }
        names.filterNot { it in exposed }.distinct().shouldBeEmpty()
      }
    }

    // The files are found, not listed, so a new demo's are checked too; a discovery that missed one would check none.
    "every demo dashboard and rule file that queries the proxy's or agent's series should be checked" {
      demoSources.keys shouldContainAll DEMO_SOURCES_QUERYING
    }

    // The next spec dates a series by the changelog, and can't check one the changelog doesn't name.
    "the changelog should name every series" {
      (documentedNames.values.toSet() - UNDATED_SERIES).filterNot { it in arrivals }.shouldBeEmpty()
    }

    // The Rust demo named 4.7.0, though its tour reads proxy_tls_handshake_failures_total, new in 4.10.0, so make up
    // ran releases without it (December 27 #30). This is a floor, not the value: a demo can need a later release for
    // more than its series.
    "every demo's NEEDS_RELEASE_AFTER should be no older than the last release without a series the demo names" {
      demos.flatMap(::seriesOf).shouldNotBeEmpty()
      demos.forEach { demo ->
        val release = NEEDS_RELEASE_AFTER.find(File(demo, "demo.sh").readText())?.groupValues?.get(1)
        withClue("${demo.name} runs the releases after $release") {
          changelog.keys shouldContain release
          val oldestRun = changelog.keys.indexOf(release) - 1
          seriesOf(demo).filter { (arrivals[it] ?: oldestRun) < oldestRun }.shouldBeEmpty()
        }
      }
    }

    // The website names series in its tables and in the troubleshooting steps an operator turns into a query or an
    // alert, where a name that isn't exposed matches nothing, as silently as in a dashboard.
    "every proxy and agent series named on the website should be exposed" {
      val named = WebsitePages.inlineCode.mapValues { (_, code) -> code.flatMap(::seriesNamedIn) }
      named.values.flatten().shouldNotBeEmpty()
      named
        .mapValues { (_, names) -> names.filterNot(::isDocumented).distinct() }
        .filterValues { it.isNotEmpty() } shouldBe emptyMap()
    }

    // With two proxies (or two environments) in one Prometheus, a proxy panel that ignores the pickers mixes them.
    "every proxy dashboard query should filter by the job and instance pickers" {
      val selectors = selectors(PROXY_DASHBOARD, "proxy_")
      selectors.shouldNotBeEmpty()
      selectors
        .filterNot { $$"""job=~"$job"""" in it && $$"""instance=~"$instance"""" in it }
        .shouldBeEmpty()
    }

    "every agents dashboard query should filter by the agent picker" {
      val selectors = selectors(AGENTS_DASHBOARD, "agent_")
      selectors.shouldNotBeEmpty()
      selectors
        .filterNot { $$"job=~\"$agent\"" in it }
        .shouldBeEmpty()
    }

    ([PROXY_DASHBOARD, AGENTS_DASHBOARD] + demoSources.keys.filter { it.endsWith(".json") }).forEach { file ->
      // Grafana takes the last of two, so an edit to the first changes nothing. YAML has all of JSON, and its parser,
      // unlike the JSON one, refuses an object that gives a key twice.
      "no object in $file should give a key twice" {
        shouldNotThrowAny { Yaml.default.parseToYamlNode(File(file).readText()) }
      }

      // A restart gives a proxy or an agent a new launch_id, so its per-launch series end and new ones begin. A panel
      // that shows one value per series shows each launch that ran during the dashboard's range when it asks for that
      // range: the proxy dashboard's Uptime and Version stats showed three proxies after two restarts in the hour.
      // Asked for an instant, or for the launches added up, it shows only what runs now.
      "every panel in $file that shows one value per series should query per-launch series for an instant" {
        perLaunch shouldContainAll
          ["proxy_start_time_seconds", "proxy_build_info", "agent_start_time_seconds", "agent_build_info"]
        reducingTargets(File(file).readText())
          .filter { (_, target) -> metricNames(target.expr).any { it in perLaunch } }
          .filterNot { (_, target) -> target.isInstant || aggregatesLaunches(target.expr) }
          .map { (title, target) -> "$title: ${target.expr}" }
          .shouldBeEmpty()
      }
    }

    // Prometheus refuses a query that finds two series on the one side of a match, as it does for a moment when another
    // agent takes over the path that serves a proxy's metrics: both targets have the proxy's job and instance. So the
    // one side, which each is without a group_left, is aggregated by the labels it's matched on, and those group_left
    // takes from it.
    "every query that matches two series should take its one side once for each set of the labels it matches on" {
      val matches = inEveryQuery(VECTOR_MATCH)
      matches.shouldNotBeEmpty()
      matches
        .filterNot { (_, expr, match) ->
          val (on, groupLeft, by) = match.destructured.toList().map(::labelNames)
          val left = LEFT_AGGREGATION.find(expr.substring(0, match.range.first))?.groupValues?.get(1).orEmpty()
          by == on + groupLeft && ("group_left" in match.value || labelNames(left) == on)
        }.map { (file, expr, _) -> "$file: $expr" }
        .shouldBeEmpty()
    }

    // A load balancer asks the scrape port for / every few seconds, which is no scrape: in a success rate or an error
    // count, each of its requests reads as a scrape that failed. A query for every type by name, or for how many
    // requests there were, may have them.
    "every success rate and error count should leave out the requests for /" {
      val counts = inEveryQuery(SCRAPES_LESS_SOME)
      counts.shouldNotBeEmpty()
      counts
        .filterNot { (_, _, match) -> "missing_path" in match.value }
        .map { (file, expr, _) -> "$file: $expr" }
        .shouldBeEmpty()
    }

    // ProxyPathRejections warns of a path an agent keeps asking for, which it does only for a cause it retries, so one
    // it doesn't has to be in ProxyPathNotRetried to raise an alert. Two are left out there: invalid_agent, which a
    // connection on its way out gets, and binding_mismatch, which ProxyBindingMismatches warns of.
    "the alert on paths an agent doesn't ask for again should name each cause it doesn't retry" {
      val leftOut = RETRYABLE_CAUSES.map { it.metricLabel } + "invalid_agent" + "binding_mismatch"
      val named = PATH_CAUSES.captures(File(ALERT_RULES).readText())
      named.shouldNotBeEmpty()
      named.forEach { it.split("|").toSet() shouldBe REJECTION_CAUSES.toSet() - leftOut.toSet() }
    }

    // The page has its reader delete the rules of these names from grafana/alerts.yml, and load these in their place.
    "each alert for a high-availability pair should be one of $ALERT_RULES, with its wait and severity" {
      alerts(ALERT_RULES) shouldContainAll alerts(HA_PAIR_RULES)
    }

    // The exposed name is what dashboards and docs copy, so the source declares it too.
    "every counter should be declared with the _total name it is exposed as" {
      snapshots
        .filterIsInstance<CounterSnapshot>()
        .map { it.metadata.originalName }
        .filterNot { it.endsWith("_total") }
        .shouldBeEmpty()
    }

    // The proxy's and agent's latency histograms are built with SCRAPE_LATENCY_BUCKETS, but the metrics doc kept giving
    // the agent's range as 5ms–10s after the agent moved to them (November #29).
    "the latency histograms' bucket ranges in $METRICS_DOC should span SCRAPE_LATENCY_BUCKETS" {
      val latencyHistograms =
        snapshots
          .filterIsInstance<HistogramSnapshot>()
          .map { it.metadata.name }
          .filter { it.endsWith(LATENCY_SUFFIX) }
      val ranges = bucketRanges(File(METRICS_DOC).readText()).filterKeys { it.endsWith(LATENCY_SUFFIX) }
      ranges.keys shouldBe latencyHistograms.toSet()
      ranges.values
        .map { range -> range.split("–").map(::seconds) }
        .distinct() shouldBe [[SCRAPE_LATENCY_BUCKETS.first(), SCRAPE_LATENCY_BUCKETS.last()]]
    }

    "the latency bucket bounds $METRICS_DOC and the website's Monitoring page list should be SCRAPE_LATENCY_BUCKETS" {
      [File(METRICS_DOC).readText(), WebsitePages.prose.getValue(MONITORING_PAGE)]
        .map(::latencyBounds) shouldBe List(2) { SCRAPE_LATENCY_BUCKETS.toList() }
    }
  }

  companion object {
    private const val PROXY_DASHBOARD = "grafana/prometheus-proxy.json"
    private const val AGENTS_DASHBOARD = "grafana/prometheus-agents.json"
    private const val MONITORING_SNIPPETS = "src/test/kotlin/website/MonitoringExamples.txt"
    private const val METRICS_DOC = "docs/metrics-and-grafana.md"
    private const val ALERT_RULES = "grafana/alerts.yml"
    private const val HA_PAIR_RULES = "src/test/kotlin/website/HaPairAlerts.yml"
    private const val MONITORING_PAGE = "monitoring.md"
    private const val DEMOS_DIR = "demos"
    private const val DEMO_DASHBOARDS = "grafana/dashboards"
    private const val DEMO_PROMETHEUS = "prometheus"
    private const val PROMETHEUS_CONFIG = "prometheus.yml"

    // What a demo's build, or its Python, writes, which isn't the demo's own text
    private val BUILD_DIRS = ["build", "target", ".gradle", ".kotlin", "__pycache__"]
    private val NEEDS_RELEASE_AFTER = Regex("""(?m)^NEEDS_RELEASE_AFTER=(\S+)$""")
    private val CHANGELOG_SECTION = Regex("""(?m)^## \[""")

    // Series older than any the changelog names, which every demo's release has
    private val UNDATED_SERIES: Set<String> =
      [
        "agent_start_time_seconds",
        "proxy_chunk_context_map_size",
        "proxy_cumulative_agent_backlog_size",
        "proxy_scrape_map_size",
      ]

    // The demos' files that query the proxy's or agent's series, each of which the discovery has to find
    private val DEMO_SOURCES_QUERYING =
      [
        "$DEMOS_DIR/basics/$DEMO_DASHBOARDS/demo-overview.json",
        "$DEMOS_DIR/basics/$DEMO_PROMETHEUS/demo-alerts.yml",
        "$DEMOS_DIR/network/$DEMO_DASHBOARDS/network-overview.json",
        "$DEMOS_DIR/network/$DEMO_PROMETHEUS/network-alerts.yml",
        "$DEMOS_DIR/ktor/$DEMO_DASHBOARDS/coffee-shop.json",
        "$DEMOS_DIR/plain-kotlin/$DEMO_DASHBOARDS/bakery.json",
        "$DEMOS_DIR/go/$DEMO_DASHBOARDS/food-trucks.json",
        "$DEMOS_DIR/rust/$DEMO_DASHBOARDS/vending-machines.json",
      ]
    private const val LATENCY_SUFFIX = "_latency_seconds"
    private const val LATENCY_BOUNDS = "Latency buckets:"
    private const val MILLIS_PER_SECOND = 1_000.0
    private val MATCHERS = Regex("""\{[^}]*}""")
    private val GROUPING = Regex("""\b(?:by|without|on|ignoring|group_left|group_right)\s*\([^)]*\)""")
    private val METRIC_NAME = Regex("""\b(?:(?:proxy|agent)_[a-z_]+|up)\b""")

    // A metric name with its label matchers, if it has any.
    private val SELECTOR = Regex("""\b(?:proxy|agent)_[a-z_]+(?:\{[^}]*})?""")

    // The panel types that show one value per series, which a range query gives one for every series in the range.
    private val REDUCING_PANELS: Set<String> = ["stat", "gauge", "bargauge", "table", "piechart"]

    // An aggregation operator, with its by or without clause and that clause's labels, when it has one.
    private val AGGREGATION =
      Regex(
        """\b(?:sum|count|min|max|avg|group|stddev|stdvar|topk|bottomk|quantile)""" +
          """\s*(?:(by|without)\s*\(([^)]*)\)\s*)?\(""",
      )

    // An operator's on clause, the labels of its group_left, if it has one, and those its right side is aggregated by,
    // if it is, past any parenthesis and factor before it. Not that of and, or, or unless, which may match several
    // series.
    private val VECTOR_MATCH =
      Regex(
        """(?<!\b(?:and|or|unless) )\bon\s*\(([^)]*)\)\s*(?:group_left\s*\(([^)]*)\)\s*)?""" +
          """[(\s\d.*]*(?:[a-z]+\s+by\s*\(([^)]*)\))?""",
      )

    // The labels the left side of an operator is aggregated by, when it's one aggregation, which may hold a call.
    private val LEFT_AGGREGATION =
      Regex("""\bby\s*\(([^)]*)\)\s*\((?:[^()]|\([^()]*\))*\)\s*(?:[-+*/%^]|[=!<>]=?)\s*$""")

    // The proxy's scrape requests as what a rate divides by, or less those of some types.
    private val SCRAPES_LESS_SOME =
      Regex(
        """/\s*sum\s*\(rate\(proxy_scrape_requests_total(?:\{[^}]*})?""" +
          """|proxy_scrape_requests_total\{[^}]*type!=?~?[^}]*}""",
      )

    // The causes a rule names of the paths the proxy refused.
    private val PATH_CAUSES = Regex("""proxy_path_rejections_total\{cause=~"([^"]+)"""")

    // A proxy or agent series name in prose, or a prefix of names ending in *. A word that only contains one, such as
    // the --agent_port flag, the proxy_service.proto file, or nginx's $proxy_add_x_forwarded_for variable, is not a
    // series.
    private val PROSE_SERIES = Regex("""(?<![\w./$-])(?:proxy|agent)_[a-z0-9_]+\*?(?![\w.])""")

    // The words with a series' prefix that the pages give as label values and label names, not series: the scrape
    // outcomes the proxy records in proxy_scrape_requests_total's type label, taken from the code that records them,
    // the label agent_scrape_request_latency_seconds carries the agent's name in, the nginx directives the pages on
    // running behind nginx name, and Prometheus's proxy_url scrape setting, which the Alternatives page names.
    private val NOT_SERIES =
      buildSet {
        addAll(ProxyFailure.entries.map { it.label }.toSet())
        add(ScrapeDispatch.IN_FLIGHT_LIMIT_LABEL)
        add(ScrapeDispatch.IDENTITY_IN_FLIGHT_LIMIT_LABEL)
        add(ScrapeDispatch.BACKLOG_FULL_LABEL)
        add("agent_name")
        addAll(["proxy_pass", "proxy_set_header", "proxy_url"])
      }

    private val SNIPPET =
      Regex("""; --8<-- \[start:promql-[^\]]+]\n(.*?)\n; --8<-- \[end:""", RegexOption.DOT_MATCHES_ALL)
    private val PROMQL_BLOCK = Regex("""```promql\n(.*?)```""", RegexOption.DOT_MATCHES_ALL)
  }
}

// The first group of every match of this regex in [text].
private fun Regex.captures(text: String): List<String> = findAll(text).map { it.groupValues[1] }.toList()

// A Grafana query's PromQL.
private val JsonObject.expr: String
  get() = (this["expr"] as? JsonPrimitive)?.content.orEmpty()

// Whether a Grafana query asks for an instant rather than a range.
private val JsonObject.isInstant: Boolean
  get() = (this["instant"] as? JsonPrimitive)?.booleanOrNull == true
