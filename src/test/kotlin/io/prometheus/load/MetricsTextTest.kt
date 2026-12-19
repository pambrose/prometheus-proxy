@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.prometheus.load.support.MetricsText

class MetricsTextTest : StringSpec() {
  init {
    val page =
      """
      # HELP proxy_agent_map_size Proxy connected agents
      # TYPE proxy_agent_map_size gauge
      proxy_agent_map_size 12.0
      jvm_memory_used_bytes{area="heap",id="G1 Eden Space"} 1024.0
      jvm_memory_used_bytes{area="heap",id="G1 Old Gen"} 2048.0
      jvm_memory_used_bytes{area="nonheap",id="Metaspace"} 4096.0
      odd_labels{text="a } brace, a \"quote\", and a \\ slash",n="x\ny"} 3 1700000000000
      big_value +Inf
      small_value -Inf
      """.trimIndent()

    "value should read a sample's value, skipping comments" {
      MetricsText(page).value("proxy_agent_map_size") shouldBe 12.0
    }

    "value should take the first sample whose labels include those asked for" {
      MetricsText(page).value("jvm_memory_used_bytes", mapOf("id" to "G1 Old Gen")) shouldBe 2048.0
    }

    "sum should add up every sample whose labels include those asked for" {
      val metrics = MetricsText(page)
      metrics.sum("jvm_memory_used_bytes", mapOf("area" to "heap")) shouldBe 3072.0
      metrics.sum("jvm_memory_used_bytes") shouldBe 7168.0
    }

    "a missing metric or label match should be null, not zero" {
      val metrics = MetricsText(page)
      metrics.value("proxy_path_map_size").shouldBeNull()
      metrics.sum("jvm_memory_used_bytes", mapOf("area" to "offheap")).shouldBeNull()
    }

    "a label value should keep its escapes' characters and a quoted brace, and the timestamp be ignored" {
      val sample = MetricsText(page).samples.single { it.name == "odd_labels" }
      sample.labels shouldBe mapOf("text" to """a } brace, a "quote", and a \ slash""", "n" to "x\ny")
      sample.value shouldBe 3.0
    }

    "infinite values should parse" {
      val metrics = MetricsText(page)
      metrics.value("big_value") shouldBe Double.POSITIVE_INFINITY
      metrics.value("small_value") shouldBe Double.NEGATIVE_INFINITY
    }

    "a line that isn't a sample should be skipped" {
      MetricsText("garbage\nname{unclosed=\"x\" 1\nname not_a_number\nok 1").samples shouldHaveSize 1
    }
  }
}
