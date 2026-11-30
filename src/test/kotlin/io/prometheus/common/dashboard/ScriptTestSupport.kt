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

@file:Suppress("UndocumentedPublicFunction")

package io.prometheus.common.dashboard

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

// The dashboards' scripts as their files spell them, and the script tags a page renders, read back from its markup,
// shared by the specs of the scripts, of the pages that load them, and of the routes that serve them.

/** A dashboard script's text, as [DashboardAssets] serves it. */
internal fun scriptText(file: String): String = String(checkNotNull(DashboardAssets.bytes(file)), Charsets.UTF_8)

/** The body of the script's function [name], up to the next function at its top level, inside its IIFE. */
internal fun String.functionBody(name: String): String =
  substringAfter("function $name(").substringBefore("\n  function ")

/**
 * The scripts [page] loads from files in its head, deferred, in order: each its src, and its `data-config` parsed, or
 * null for none. htmx's own, which aren't deferred, aren't among them.
 */
internal fun scriptTags(page: String): List<Pair<String, JsonObject?>> =
  Regex("""<script src="([^"]*)" defer="defer"(?: data-config="([^"]*)")?></script>""")
    .findAll(page.substringBefore("</head>"))
    .map { m -> m.groupValues[1] to m.groupValues[2].takeIf { it.isNotEmpty() }?.let(::parsedConfig) }
    .toList()

/** The URLs of the scripts [page] loads from files in its head, deferred, in order. */
internal fun scriptSrcs(page: String): List<String> = scriptTags(page).map { it.first }

/** The tags of the scripts in [page]'s body, of any kind, each of which htmx would run again on a back or forward. */
internal fun bodyScripts(page: String): List<String> =
  Regex("""<script\b[^>]*>""").findAll(page.substringAfter("<body")).map { it.value }.toList()

/** The text of each of [page]'s inline scripts, in order. */
internal fun inlineScripts(page: String): List<String> =
  Regex("""<script>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL).findAll(page).map { it.groupValues[1] }.toList()

// A data-config attribute's JSON, its escaping undone: `&amp;` last, so an escaped `&quot;` isn't unescaped twice.
private fun parsedConfig(attr: String): JsonObject =
  Json
    .parseToJsonElement(attr.replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&"))
    .jsonObject
