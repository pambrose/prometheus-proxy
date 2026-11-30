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

package io.prometheus.common.dashboard

import java.security.MessageDigest
import kotlinx.html.HEAD
import kotlinx.html.script
import kotlinx.serialization.json.JsonObject

/**
 * The dashboards' scripts, `.js` files on the classpath that the pages load as versioned assets. They are read and
 * gzipped once, when this object loads ([StaticAsset]), and [VERSION], the first 12 hex characters of the SHA-256 of
 * their bytes in [FILES] order, names the URLs they are served at ([DIR]), so a URL's content never changes and a
 * browser may keep it for a year without revalidating it (`immutable`).
 *
 * The members are declared in initialization order: each reads the ones before it.
 */
internal object DashboardAssets {
  /** The scripts, by file name, in the order [VERSION] hashes them. */
  val FILES: List<String> = listOf("bar.js", "screens.js", "dashboard.js")

  private val loaded: Map<String, StaticAsset> =
    load(FILES) { file ->
      DashboardAssets::class.java.classLoader.getResourceAsStream("$RESOURCE_DIR/$file")?.use { it.readBytes() }
    }

  /** What the scripts' URLs carry, so a changed script is a new URL. */
  val VERSION: String = versionOf(FILES.map { it to loaded.getValue(it).bytes })

  /** The path, under a dashboard's base, that serves [FILES]. */
  val DIR: String = "assets/app/$VERSION"

  /** A script, its bytes and their gzip, or null for a name that isn't one of [FILES]. */
  fun asset(file: String): StaticAsset? = loaded[file]

  /** The URL of [file] under [routeBase], which is empty for a dashboard mounted at the root. */
  fun url(
    routeBase: String,
    file: String,
  ): String {
    require(file in loaded) { "Unknown dashboard script: $file" }
    return "$routeBase/$DIR/$file"
  }

  /**
   * The version of [files], in order. Each file's name and length are hashed before its bytes, so bytes moved across
   * a file boundary change it too.
   */
  internal fun versionOf(files: List<Pair<String, ByteArray>>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    files.forEach { (name, bytes) ->
      digest.update("$name:${bytes.size}:".toByteArray(Charsets.UTF_8))
      digest.update(bytes)
    }
    return digest.digest().toHexString().take(VERSION_LENGTH)
  }

  /** Each of [names] read with [read] and gzipped, once, failing naming one that [read] finds nothing for. */
  internal fun load(
    names: List<String>,
    read: (String) -> ByteArray?,
  ): Map<String, StaticAsset> =
    names.associateWith { name ->
      StaticAsset(checkNotNull(read(name)) { "Dashboard script not on the classpath: $name" })
    }

  private const val RESOURCE_DIR = "io/prometheus/dashboard"
  private const val VERSION_LENGTH = 12
}

/**
 * A page's script tags, in its head, under [routeBase], as [DashboardAssets.url] names them: the bar's, `bar.js`,
 * first, which owns the theme button and the live region and offers the page's own script what both share, then that
 * script, [file], with the page's [config] as its `data-config` attribute, which the script reads back as JSON.
 * kotlinx.html escapes the attribute.
 *
 * Both are deferred, so they run in order once the page is parsed, before htmx's own start, as at the end of
 * `<body>`, and in the head, which htmx 4 cuts from the page a back or forward refetches before it runs the scripts of
 * what it swaps into `<body>`: so each runs once per page load, never again on a history restore, which would add a
 * second set of its listeners.
 */
internal fun HEAD.pageScripts(
  routeBase: String,
  file: String,
  config: JsonObject,
) {
  script(src = DashboardAssets.url(routeBase, "bar.js")) { defer = true }
  script(src = DashboardAssets.url(routeBase, file)) {
    defer = true
    attributes["data-config"] = config.toString()
  }
}
