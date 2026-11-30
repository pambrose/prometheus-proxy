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

package io.prometheus.proxy.relay

import io.kotest.core.spec.style.StringSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.prometheus.agent.relay.RelayCodec
import io.prometheus.common.proxyOptions

class RelayCutTest : StringSpec() {
  // A kind of relayed string a proxy setting limits: its limit in the limits, and its cut.
  private class Kind(
    val name: String,
    val limitOf: (RelayFieldLimits) -> Int,
    val cutOf: (RelayCut, String) -> String,
  )

  private val kinds =
    listOf(
      Kind("field", { it.field }, RelayCut::field),
      Kind("path", { it.path }, RelayCut::path),
      Kind("url", { it.url }, RelayCut::url),
      Kind("labels", { it.labels }, RelayCut::labels),
    )

  // A string as a hostile agent sends one, uncut: as long as a relay message can be.
  private val hostile = "x".repeat(RelayCodec.MAX_MESSAGE_BYTES)

  // Each kind's limit in [limits].
  private fun limitsIn(limits: RelayFieldLimits) = kinds.map { it.name to it.limitOf(limits) }

  // Each kind's limit with every setting at [setting].
  private fun limitsAt(setting: Int) = limitsIn(relayLimits(setting))

  // How much of the hostile string each kind's cut keeps, with every setting at [setting].
  private fun keptAt(setting: Int) = kinds.map { it.name to it.cutOf(relayCut(setting), hostile).length }

  // [n] for each kind.
  private fun each(n: Int) = kinds.map { it.name to n }

  // The limits of the proxy's settings: the defaults, but for any [overrides] sets.
  private fun limitsOf(vararg overrides: String) =
    RelayFieldLimits.of(proxyOptions(overrides.map { "-Dproxy.internal.$it" }).configVals.proxy.internal)

  init {
    "a setting of 0, unlimited for what an agent registers, should keep 4,096 characters of each relayed kind" {
      RelayLimits.TEXT shouldBe 4_096
      limitsAt(0) shouldBe each(RelayLimits.TEXT)
      keptAt(0) shouldBe each(RelayLimits.TEXT)
    }

    "a negative setting should keep 4,096 characters of each relayed kind, as 0 does" {
      limitsAt(-1) shouldBe each(RelayLimits.TEXT)
      keptAt(-1) shouldBe each(RelayLimits.TEXT)
    }

    "a setting below 4,096 should keep that many characters of each relayed kind" {
      listOf(1, 100, RelayLimits.TEXT - 1, RelayLimits.TEXT).forAll { setting ->
        limitsAt(setting) shouldBe each(setting)
        keptAt(setting) shouldBe each(setting)
      }
    }

    "a setting above 4,096 should keep no more of each relayed kind than an agent sends of any string" {
      listOf(RelayLimits.TEXT + 1, 10_000, Int.MAX_VALUE).forAll { setting ->
        limitsAt(setting) shouldBe each(RelayLimits.TEXT)
        keptAt(setting) shouldBe each(RelayLimits.TEXT)
      }
    }

    "each kind should read its own setting" {
      limitsIn(RelayFieldLimits.of(field = 10, path = 20, url = 30, labels = 40)) shouldBe
        listOf("field" to 10, "path" to 20, "url" to 30, "labels" to 40)
      limitsIn(RelayFieldLimits.of(field = 0, path = 100, url = 10_000, labels = -5)) shouldBe
        listOf("field" to RelayLimits.TEXT, "path" to 100, "url" to RelayLimits.TEXT, "labels" to RelayLimits.TEXT)
    }

    "the proxy's settings should give each kind its own, at most 4,096, and 4,096 for one at 0" {
      // The defaults: maxAgentFieldLength, maxPathLength, maxTargetUrlLength, and maxLabelsSizeBytes, past 4,096.
      limitsIn(limitsOf()) shouldBe listOf("field" to 256, "path" to 512, "url" to 2_048, "labels" to RelayLimits.TEXT)
      val settings = listOf("maxAgentFieldLength", "maxPathLength", "maxTargetUrlLength", "maxLabelsSizeBytes")
      limitsIn(limitsOf(*settings.map { "$it=0" }.toTypedArray())) shouldBe each(RelayLimits.TEXT)
      limitsIn(limitsOf(*settings.map { "$it=100000" }.toTypedArray())) shouldBe each(RelayLimits.TEXT)
      limitsIn(limitsOf(*settings.map { "$it=100" }.toTypedArray())) shouldBe each(100)
    }

    "free text should keep 4,096 characters, whatever the settings" {
      listOf(0, 100, 10_000).forAll { relayCut(it).text(hostile).length shouldBe RelayLimits.TEXT }
    }

    "a path row should be kept to 4,096 characters with a setting of 0 or past it, and to a lower setting's" {
      listOf(0, 10_000).forAll { setting ->
        relayCut(setting).keepsPath("p".repeat(RelayLimits.TEXT)).shouldBeTrue()
        relayCut(setting).keepsPath("p".repeat(RelayLimits.TEXT + 1)).shouldBeFalse()
      }
      relayCut(100).keepsPath("p".repeat(100)).shouldBeTrue()
      relayCut(100).keepsPath("p".repeat(101)).shouldBeFalse()
    }

    "an agent's longest string should be kept whole with a setting of 0 or past 4,096" {
      val value = "v".repeat(RelayLimits.TEXT)
      listOf(0, 10_000).forAll { setting -> kinds.forAll { it.cutOf(relayCut(setting), value) shouldBe value } }
    }
  }
}
