@file:Suppress("UndocumentedPublicFunction")

package io.prometheus.common.dashboard

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import java.util.zip.GZIPInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

// The dashboards' scripts as their files spell them, the htmx files they run on, the script tags a page renders, read
// back from its markup, and the checks of what a dashboard serves them and its other versioned assets as, shared by
// the specs of the scripts, of the pages that load them, and of the routes that serve them. Its shouldPrecede is every
// spec's check of an order, CiHygieneTest's of the release's steps among them.

/** The `Cache-Control` of everything a dashboard serves at a versioned URL: kept for a year, never revalidated. */
internal const val YEAR_CACHED = "max-age=31536000, public, immutable"

/** The `Content-Type` a dashboard serves its own scripts as. */
internal const val SCRIPT_TYPE = "application/javascript; charset=UTF-8"

/** A dashboard script's bytes, as [DashboardAssets] serves them. */
internal fun scriptBytes(file: String): ByteArray = checkNotNull(DashboardAssets.asset(file)).bytes

/** A dashboard script's text, as [DashboardAssets] serves it. */
internal fun scriptText(file: String): String = String(scriptBytes(file), Charsets.UTF_8)

/** A classpath resource's bytes, as an asset route reads them. */
internal fun resourceBytes(path: String): ByteArray =
  checkNotNull(DashboardServer::class.java.classLoader.getResourceAsStream(path)) { "No $path on the classpath" }
    .use { it.readBytes() }

/**
 * A file of htmx's WebJar, at the version the dashboards serve, as its text: [path] is under its `dist/`, as
 * `htmx.js` or `ext/hx-ws.js`, the sources of the minified files the dashboards serve.
 */
internal fun htmxText(path: String): String =
  String(
    resourceBytes("META-INF/resources/webjars/htmx.org/${DashboardServer.HTMX_VERSION}/dist/$path"),
    Charsets.UTF_8,
  )

/** [bytes] gunzipped. */
internal fun gunzip(bytes: ByteArray): ByteArray = GZIPInputStream(bytes.inputStream()).use { it.readBytes() }

/**
 * Checks that [url] serves [bytes] as [type], kept for good ([YEAR_CACHED]): the bytes themselves to a request that
 * doesn't take gzip, and gzipped, with `Content-Encoding: gzip`, to one that does, each with `Vary: Accept-Encoding`.
 * [request] adds what each request carries besides, as a session's cookie.
 */
internal suspend fun HttpClient.shouldServeAsset(
  url: String,
  bytes: ByteArray,
  type: String,
  request: HttpRequestBuilder.() -> Unit = {},
) {
  val plain = get(url, request)
  val gzipped =
    get(url) {
      request()
      header(HttpHeaders.AcceptEncoding, "gzip, deflate, br")
    }
  [plain, gzipped].forEach { response ->
    response.status shouldBe HttpStatusCode.OK
    response.headers[HttpHeaders.ContentType] shouldBe type
    response.headers.getAll(HttpHeaders.CacheControl) shouldBe [YEAR_CACHED]
    response.headers.getAll(HttpHeaders.Vary) shouldBe [HttpHeaders.AcceptEncoding]
  }
  plain.headers[HttpHeaders.ContentEncoding] shouldBe null
  plain.readRawBytes().toList() shouldBe bytes.toList()
  gzipped.headers[HttpHeaders.ContentEncoding] shouldBe "gzip"
  gunzip(gzipped.readRawBytes()).toList() shouldBe bytes.toList()
}

/**
 * Checks the scripts [page] loads from the dashboard at [base] and [routeBase]: [files], in order, each its file's
 * bytes as JavaScript, as [shouldServeAsset] checks, to a request with [session], and, when [session] is given,
 * refused with a 401 without it.
 */
internal suspend fun HttpClient.shouldServePageScripts(
  base: String,
  page: String,
  files: List<String>,
  session: (HttpRequestBuilder.() -> Unit)? = null,
  routeBase: String = "/dashboard",
) {
  val srcs = scriptSrcs(page)
  srcs shouldBe files.map { DashboardAssets.url(routeBase, it) }
  srcs.zip(files).forEach { (src, file) ->
    shouldServeAsset("$base$src", scriptBytes(file), SCRIPT_TYPE, session ?: {})
    if (session != null) get("$base$src").status shouldBe HttpStatusCode.Unauthorized
  }
}

/**
 * Checks that this text holds each of [snippets], each first found after the one before it. A comparison of `indexOf`s
 * passed with a snippet missing, as its -1 is less than anything: a test of a call's order passed with the call gone.
 */
internal fun String.shouldPrecede(vararg snippets: String) {
  require(snippets.size >= 2) { "An order takes two snippets or more" }
  withClue("Snippets the text lacks") { snippets.filter { it !in this } shouldBe [] }
  withClue("The snippets in the order the text first holds them") {
    snippets.sortedBy { indexOf(it) } shouldBe snippets.toList()
  }
}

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
