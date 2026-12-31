package io.prometheus.agent

import io.prometheus.BuildConfig
import io.prometheus.metrics.model.registry.PrometheusRegistry
import kotlinx.coroutines.Job
import java.util.Properties

// The libraries an app can hold below the versions the agent runs on: with its dependency management, as Spring Boot's
// does, or, in a Maven build, with a library it lists before the agent, whose versions win.
// kotlinx-coroutines: Spring Boot 4.0 and 4.1 set it to 1.10.2, which lacks the runBlocking that the agent and Ktor are
// compiled to call. The Prometheus Java client: Spring Boot 4.0 and 4.1.0 set it to 1.4.3 and 1.5.1, which lack the
// metric family descriptors the agent's metrics are named by, and refuse a gauge named agent_build_info. protobuf-java:
// the agent's gRPC messages refuse one older than the protoc they're generated with. Netty: Spring Boot 4.0.7 and
// earlier set one without a class the agent's gRPC calls, and a library that names some of Netty's modules, as Lettuce
// 6 does, leaves the rest at the agent's version, which can't run on its older ones. Any of them fails the agent once
// it runs, with a NoSuchMethodError, an ExceptionInInitializerError, or the like, and leaves the app running with an
// agent that never serves, so an embedded agent checks them before it starts. A version it can't read, from a library
// packaged without it, passes, but for Netty's, which is checked by loading what the agent needs of it.
internal object RuntimeLibraries {
  internal const val MIN_COROUTINES = "1.11.0"
  internal const val MIN_PROMETHEUS_CLIENT = "1.7.0"
  internal const val MIN_PROTOBUF = BuildConfig.PROTOC_VERSION
  internal const val MIN_NETTY = "4.2.16.Final"

  // A library, the version the agent needs, the Spring Boot property that sets it and the releases that set it lower,
  // or null when none does, and the version this JVM has, or null when it can't be read.
  internal class Library(
    val name: String,
    val minimum: String,
    val springBootProperty: String,
    val springBootReleases: String?,
    val version: String?,
  ) {
    // Why the agent can't run with this version, or null when it can, or the version can't be read
    fun problem(): String? =
      version
        ?.takeUnless { isAtLeast(it, minimum) }
        ?.let { found ->
          val asSpringBoot = springBootReleases?.let { ", as Spring Boot $it do" }.orEmpty()
          "The agent needs $name $minimum or later, and finds $found, which the app's dependency management " +
            "sets$asSpringBoot, or a library it lists before the agent. Set it to $minimum or later in the app's " +
            "build, with Spring Boot through its $springBootProperty property."
        }
  }

  // The libraries the agent checks, with the versions this JVM has
  internal fun installed(): List<Library> =
    [
      Library(
        name = "kotlinx-coroutines",
        minimum = MIN_COROUTINES,
        springBootProperty = "kotlin-coroutines.version",
        springBootReleases = "4.0 and 4.1",
        version = resourceText(Job::class.java, "META-INF/kotlinx_coroutines_core.version")?.trim(),
      ),
      Library(
        name = "the Prometheus Java client",
        minimum = MIN_PROMETHEUS_CLIENT,
        springBootProperty = "prometheus-client.version",
        springBootReleases = "4.0 and 4.1.0",
        version = pomVersion(PrometheusRegistry::class.java, "io.prometheus", "prometheus-metrics-model"),
      ),
      Library(
        name = "protobuf-java",
        minimum = MIN_PROTOBUF,
        springBootProperty = "protobuf-java.version",
        springBootReleases = null,
        version = protobufVersion(),
      ),
      Library(
        name = "Netty",
        minimum = MIN_NETTY,
        springBootProperty = "netty.version",
        springBootReleases = "4.0.7 and earlier",
        version = unusableNettyVersion(),
      ),
    ]

  /** Throws [IllegalStateException], naming each library [libraries] has below the version the agent needs. */
  fun requireSupported(libraries: List<Library> = installed()) {
    val problems = libraries.mapNotNull { it.problem() }
    check(problems.isEmpty()) { problems.joinToString(" ") }
  }

  // Whether [version] is [minimum] or later, by their leading dotted numbers, so 1.11.0-RC2 is 1.11.0. A version with
  // no leading number can't be compared, and passes.
  internal fun isAtLeast(
    version: String,
    minimum: String,
  ): Boolean {
    fun numbers(v: String) = v.split('.', '-', '+').map { it.toIntOrNull() }.takeWhile { it != null }.filterNotNull()
    val found = numbers(version)
    val needed = numbers(minimum)
    val first =
      (0 until maxOf(found.size, needed.size))
        .map { found.getOrElse(it) { 0 }.compareTo(needed.getOrElse(it) { 0 }) }
        .firstOrNull { it != 0 }
    return found.isEmpty() || (first ?: 0) >= 0
  }

  // protobuf-java's version, whose jar has no pom.properties: the constants of its RuntimeVersion, read by reflection,
  // since the compiler copies those of the version it compiles against. 3.x has no such class.
  private fun protobufVersion(): String =
    try {
      val version = Class.forName("com.google.protobuf.RuntimeVersion")
      ["MAJOR", "MINOR", "PATCH"].joinToString(".") { version.getField(it).getInt(null).toString() }
    } catch (_: ClassNotFoundException) {
      "3.x"
    }

  // The classes that need the most of Netty, each of which fails to load where the agent could never connect: gRPC's
  // connection handler makes a cumulator of Netty's, a class of 4.2.16 and later, and the other two, in Netty's modules
  // for HTTP/2 and for connections, use classes a netty-common of 4.1 lacks.
  private val NETTY_USERS =
    [
      "io.grpc.netty.GrpcHttp2ConnectionHandler",
      "io.netty.handler.codec.http2.Http2CodecUtil",
      "io.netty.channel.nio.NioEventLoop",
    ]

  // The modules those classes find too old: the one every other needs, and the cumulator's
  private val NETTY_MODULES = ["netty-common", "netty-codec-base"]

  // Netty's version, when the agent can't run on it, and null when it can, whatever the version: Spring Boot 4.1.0's
  // older gRPC runs on an older Netty. A Maven app can have its modules at several versions, so this gives the one
  // that's too old. With none too old, or none to read, the failure itself says what's missing.
  private fun unusableNettyVersion(): String? =
    try {
      NETTY_USERS.forEach { loadIfPresent(it) }
      null
    } catch (e: LinkageError) {
      NETTY_MODULES
        .mapNotNull { pomVersion(RuntimeLibraries::class.java, "io.netty", it) }
        .firstOrNull { !isAtLeast(it, MIN_NETTY) }
        ?: throw e
    }

  // Loads the class, when there's one by that name. A later release the app holds may have dropped or renamed it, which
  // is no sign of an old one.
  private fun loadIfPresent(name: String) {
    try {
      Class.forName(name)
    } catch (_: ClassNotFoundException) {
      // Nothing to check
    }
  }

  private fun resourceText(
    anchor: Class<*>,
    path: String,
  ): String? = anchor.classLoader?.getResourceAsStream(path)?.use { it.readBytes().decodeToString() }

  // The version in the pom.properties a Maven-built jar carries, read through the class loader of a class in it
  private fun pomVersion(
    anchor: Class<*>,
    group: String,
    artifact: String,
  ): String? =
    resourceText(anchor, "META-INF/maven/$group/$artifact/pom.properties")
      ?.let { text -> Properties().apply { load(text.reader()) }.getProperty("version") }
}
