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

package io.prometheus.common.dashboard

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs

/**
 * [StaticAsset]: an asset's bytes gzipped once, as it's made, and which `Accept-Encoding` headers take them. What the
 * routes answer with them is `DashboardResponsesTest`'s.
 */
class StaticAssetTest : StringSpec() {
  init {
    "an asset should keep its bytes, and their gzip, made once, which unzips to them" {
      val bytes = "up{job=\"a\"} 1\n".repeat(200).toByteArray()
      val asset = StaticAsset(bytes)

      asset.bytes shouldBeSameInstanceAs bytes
      // The same array each time: compressed when the asset was made, never when it's read.
      asset.gzipped shouldBeSameInstanceAs asset.gzipped
      asset.gzipped.size shouldBeLessThan bytes.size
      gunzip(asset.gzipped).toList() shouldBe bytes.toList()
    }

    "an empty asset should gzip to a stream that unzips to nothing" {
      gunzip(StaticAsset(ByteArray(0)).gzipped).size shouldBe 0
    }

    // As Ktor's Compression plugin reads the header: gzip's own quality, or else the wildcard's, above zero.
    "an Accept-Encoding should allow gzip when it names gzip, or else *, above quality zero" {
      val cases =
        mapOf(
          null to false,
          "" to false,
          "gzip" to true,
          "GZip" to true,
          "gzip, deflate, br, zstd" to true,
          "br;q=1.0, gzip;q=0.5" to true,
          "deflate" to false,
          "identity" to false,
          "x-gzip" to false,
          "gzip;q=0" to false,
          "gzip;q=0.0, deflate" to false,
          "*" to true,
          "deflate, *;q=0.1" to true,
          "*;q=0" to false,
          // A coding named outright overrides the wildcard.
          "gzip;q=0, *" to false,
          "*;q=0, gzip" to true,
          // A quality outside 0 to 1 isn't one, so it counts as 1.
          "gzip;q=7" to true,
        )

      cases.keys.associateWith { StaticAsset.acceptsGzip(it) } shouldBe cases
    }
  }
}
