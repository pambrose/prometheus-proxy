@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load.support

import kotlinx.coroutines.future.await
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * The JDK's HTTP client, as the driver and the probes of the proxy use it. It keeps its connections open for the next
 * request, as Prometheus does. Ktor's CIO client opens one for each request and closes it first, which holds the local
 * port for TIME_WAIT's 30 seconds on macOS: there, a few hundred requests a second take every port of its 16,384 within
 * a minute, and the next request can't connect. The JDK 17 client has no close(); its threads are daemons, and its
 * connections close as it's collected.
 */
class LoadHttp {
  private val client =
    HttpClient
      .newBuilder()
      .version(HttpClient.Version.HTTP_1_1)
      .connectTimeout(CONNECT_TIMEOUT.toJavaDuration())
      .build()

  /** The response to a GET of [uri], its body read with [body]; it throws when none has come within [timeout]. */
  suspend fun <T> get(
    uri: URI,
    timeout: Duration,
    body: HttpResponse.BodyHandler<T>,
    request: HttpRequest.Builder.() -> Unit = {},
  ): HttpResponse<T> =
    client
      .sendAsync(HttpRequest.newBuilder(uri).timeout(timeout.toJavaDuration()).apply(request).build(), body)
      .await()

  companion object {
    const val OK = 200
    private val CONNECT_TIMEOUT = 5.seconds
  }
}
