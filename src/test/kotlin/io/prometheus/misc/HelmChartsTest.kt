@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.prometheus.evals.resolved
import io.prometheus.evals.scalarContent
import io.prometheus.evals.yamlDocuments
import java.io.File

// The Helm charts' defaults, and what the docs say of them. make helm-lint renders the templates, which needs Helm.
class HelmChartsTest : StringSpec() {
  init {
    // Both charts gave the heap 75% of 512Mi, and the container was killed (OOMKilled) once the heap had filled: with a
    // 384 MiB heap, the proxy settled at up to 630 MiB.
    "each chart should give a 384 MiB heap, and its container at least 300 MiB more" {
      for (chart in CHARTS) {
        withClue(chart) {
          val limit = mebibytes(chart, "limits")
          val heap = limit * heapPercentage(chart) / 100
          heap shouldBe DOCS_HEAP_MB
          limit - heap shouldBeGreaterThanOrEqual 300
        }
      }
    }

    "the Scaling page and each chart's README should give the charts' memory" {
      val row = WebsitePages.table(File(SCALING_PAGE).readText(), "Paths").getValue("Up to 30,000")
      row[1] shouldBe "$DOCS_HEAP_MB MiB"
      row[2] shouldBe "${mebibytes("prometheus-proxy", "limits")} MiB, the Helm chart's default"

      for (chart in CHARTS) {
        withClue(chart) {
          val values = WebsitePages.table(File("charts/$chart/README.md").readText(), "Value")
          values.getValue("resources")[1] shouldContain
            "${mebibytes(chart, "requests")}Mi, limit ${mebibytes(chart, "limits")}Mi"
          values.getValue("javaToolOptions")[1] shouldBe "`${value(chart, "javaToolOptions").scalarContent()}`"
        }
      }
    }

    "every link the charts make to the docs site should reach a page it has, and the section it names" {
      val files = File("charts").walkTopDown().filter { it.isFile }.toList()
      val links = files.flatMap { file -> WebsitePages.SITE_LINK.findAll(file.readText()).map { file to it } }
      links.shouldNotBeEmpty()

      links
        .filterNot { (_, link) -> WebsitePages.reaches(link) }
        .map { (file, link) -> "${file.path}: ${link.value}" }
        .shouldBeEmpty()
    }
  }

  private fun heapPercentage(chart: String): Int {
    val options = value(chart, "javaToolOptions").scalarContent().orEmpty()
    return requireNotNull(HEAP_PERCENTAGE.find(options)) { "no heap share in $options" }.groupValues[1].toInt()
  }

  // The memory [chart]'s resources give under [kind], requests or limits, in MiB.
  private fun mebibytes(
    chart: String,
    kind: String,
  ): Int =
    value(chart, "resources", kind, "memory")
      .scalarContent()
      .orEmpty()
      .removeSuffix("Mi")
      .toInt()

  private fun value(
    chart: String,
    vararg keys: String,
  ): YamlNode =
    keys.fold(yamlDocuments(File("charts/$chart/values.yaml").readText()).single()) { node, key ->
      requireNotNull((node as YamlMap).resolved(key)) { "$chart's values have no ${keys.joinToString(".")}" }
    }

  companion object {
    private val CHARTS = ["prometheus-proxy", "prometheus-agent"]
    private const val SCALING_PAGE = "website/prometheus-proxy/docs/scaling.md"

    // The heap the Scaling and Proxy Configuration pages say the proxy's chart gives, enough for 30,000 paths.
    private const val DOCS_HEAP_MB = 384
    private val HEAP_PERCENTAGE = Regex("""-XX:MaxRAMPercentage=(\d+)""")
  }
}
