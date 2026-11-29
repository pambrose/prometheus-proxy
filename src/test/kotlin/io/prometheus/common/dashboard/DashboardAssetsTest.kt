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
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch

/** [DashboardAssets]: the scripts load from the classpath, and their version and URLs follow their bytes. */
class DashboardAssetsTest : StringSpec() {
  init {
    "every script should load from the classpath" {
      DashboardAssets.FILES shouldBe listOf("bar.js")
      DashboardAssets.FILES.forAll { DashboardAssets.bytes(it).shouldNotBeNull().size shouldBeGreaterThan 0 }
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
      DashboardAssets.bytes("nope.js").shouldBeNull()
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
      val bar = DashboardAssets.text("bar.js")
      val guard = "if (window.dashboardBar) { window.dashboardBar.showTheme(); return; }"
      val first = bar.substringAfter("(function () {").lines().map { it.trim() }.first {
        it.isNotEmpty() &&
        !it.startsWith("//")
      }
      first shouldBe guard
      bar shouldContain "evt.target.closest('#${DashboardPage.THEME_BUTTON_ID}')"
      bar shouldContain "document.getElementById('${DashboardPage.ANNOUNCER_ID}')"
      bar shouldContain "'${DashboardPage.THEME_KEY}'"
      bar shouldContain "window.dashboardBar = { say: say, showTheme: showTheme };"
    }
  }
}
