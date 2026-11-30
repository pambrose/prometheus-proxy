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

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import kotlinx.html.div
import kotlinx.html.stream.createHTML
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * [DashboardAssets]: the scripts load from the classpath, gzipped as they load, and their version and URLs follow their
 * bytes.
 */
class DashboardAssetsTest : StringSpec() {
  init {
    "every script should load from the classpath" {
      DashboardAssets.FILES shouldBe listOf("bar.js", "screens.js", "dashboard.js")
      DashboardAssets.FILES.forAll { DashboardAssets.asset(it).shouldNotBeNull().bytes.size shouldBeGreaterThan 0 }
    }

    // Once, as each loads, never per request: a request loop on a port with no login must not cost a compression.
    "every script should be gzipped as it loads, smaller and unzipping to its bytes" {
      DashboardAssets.FILES.forAll { file ->
        val asset = DashboardAssets.asset(file).shouldNotBeNull()
        gunzip(asset.gzipped).toList() shouldBe asset.bytes.toList()
        asset.gzipped.size shouldBeLessThan asset.bytes.size
      }
      val loaded = DashboardAssets.load(listOf("a.js")) { "x".repeat(1_000).toByteArray() }.getValue("a.js")
      gunzip(loaded.gzipped).toList() shouldBe loaded.bytes.toList()
    }

    "the version should be the hash's prefix, and change with any script's bytes" {
      DashboardAssets.VERSION shouldMatch Regex("[0-9a-f]{12}")
      DashboardAssets.DIR shouldBe "assets/app/${DashboardAssets.VERSION}"

      fun version(vararg files: Pair<String, String>) =
        DashboardAssets.versionOf(files.map { (name, text) -> name to text.toByteArray() })
      version("a.js" to "x", "b.js" to "y") shouldNotBe version("a.js" to "x", "b.js" to "z")
      // Bytes moved across a file boundary change it too.
      version("a.js" to "xy", "b.js" to "") shouldNotBe version("a.js" to "x", "b.js" to "y")
      version("a.js" to "x") shouldBe version("a.js" to "x")
    }

    "an unknown script should have no bytes, and a url for one should fail" {
      DashboardAssets.asset("nope.js").shouldBeNull()
      shouldThrow<IllegalArgumentException> { DashboardAssets.url("/dashboard", "nope.js") }
    }

    "a script missing from the classpath should fail the load, naming it" {
      val missing = shouldThrow<IllegalStateException> { DashboardAssets.load(listOf("gone.js")) { null } }
      missing.message shouldContain "gone.js"
    }

    "a script's url should be under the base, or at the root" {
      DashboardAssets.url("/dashboard", "bar.js") shouldBe "/dashboard/assets/app/${DashboardAssets.VERSION}/bar.js"
      DashboardAssets.url("", "bar.js") shouldBe "/assets/app/${DashboardAssets.VERSION}/bar.js"
    }

    "the bar's script should guard a second run, and own the theme button's click" {
      val bar = scriptText("bar.js")
      val guard = "if (window.dashboardBar) { window.dashboardBar.showTheme(); return; }"
      val first = bar.substringAfter("(function () {").lines().map { it.trim() }.first {
        it.isNotEmpty() &&
        !it.startsWith("//")
      }
      first shouldBe guard
      bar shouldContain "evt.target.closest('#${DashboardPage.THEME_BUTTON_ID}')"
      bar shouldContain "window.dashboardBar = { say: say, showTheme: showTheme };"
    }

    // The bar's first, with no config, then the page's own, with its config as JSON that parses back exactly.
    "a page's script tags should be the bar's, then its own with its config" {
      val config = buildJsonObject {
        put("subject", "a \"quoted\" <name> & co")
        put("frameWidth", 1280)
      }
      listOf("/dashboard", "").forEach { routeBase ->
        scriptTags(createHTML().div { pageScripts(routeBase, "screens.js", config) }) shouldBe
          listOf(
            DashboardAssets.url(routeBase, "bar.js") to null,
            DashboardAssets.url(routeBase, "screens.js") to config,
          )
      }
    }
  }
}
