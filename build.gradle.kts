import com.github.benmanes.gradle.versions.updates.DependencyUpdatesTask
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import com.github.jengelman.gradle.plugins.shadow.transformers.ApacheNoticeResourceTransformer
import com.github.jengelman.gradle.plugins.shadow.transformers.MergeLicenseResourceTransformer
import com.google.protobuf.gradle.id
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import com.vanniktech.maven.publish.SourcesJar
import kotlinx.kover.gradle.plugin.dsl.AggregationType
import kotlinx.kover.gradle.plugin.dsl.CoverageUnit
import kotlinx.kover.gradle.plugin.dsl.GroupingEntityType
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.FileCollection
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.specs.Spec
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.build.event.BuildEventsListenerRegistry
import org.gradle.kotlin.dsl.withType
import org.jetbrains.dokka.gradle.engine.parameters.VisibilityModifier
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.jmailen.gradle.kotlinter.tasks.FormatTask
import org.jmailen.gradle.kotlinter.tasks.LintTask
import org.gradle.process.ExecOperations
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationCompletionListener
import org.gradle.tooling.events.task.TaskFinishEvent
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.inject.Inject

plugins {
  idea
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.protobuf)   // Keep in sync with grpc
  alias(libs.plugins.shadow)
  alias(libs.plugins.buildconfig)
  alias(libs.plugins.kover)
  alias(libs.plugins.detekt)
  alias(libs.plugins.ben.manes.versions)
  alias(libs.plugins.kotlinter)
  alias(libs.plugins.dokka)
  alias(libs.plugins.maven.publish)
  alias(libs.plugins.taskinfo) apply false
  alias(libs.plugins.pambrose.advisories)   // Here only: it checks the starter and the Ktor plugin too
}

// Version and group are defined in gradle.properties; a bump also updates the files step 2 of docs/RELEASE.md lists
providers.gradleProperty("overrideVersion").orNull?.let { version = it }

// BUILD_TIME and APP_RELEASE_DATE are the time of the commit the build is from, so every build of a commit makes the
// same BuildConfig. Stamped with the current time, as they were, BuildConfig changed on every Gradle invocation, which
// recompiled main each time, dropped the configuration cache, and kept compileJava, compileTestKotlin, and the tests
// from ever being up to date or coming from the build cache. A ValueSource is read on every build
// (configuration-cache-safe), so a new commit restamps them. Without git, or outside a repository, it's the current
// time.
abstract class CommitTimeValueSource : ValueSource<Long, CommitTimeValueSource.Parameters> {
  interface Parameters : ValueSourceParameters {
    val repoDir: DirectoryProperty
  }

  @get:Inject
  abstract val execOperations: ExecOperations

  override fun obtain(): Long {
    val output = ByteArrayOutputStream()
    val commitSecs =
      runCatching {
        execOperations.exec {
          commandLine("git", "log", "-1", "--format=%ct")
          workingDir = parameters.repoDir.get().asFile
          standardOutput = output
          errorOutput = OutputStream.nullOutputStream()
          isIgnoreExitValue = true
        }
        output.toString().trim().toLongOrNull()
      }.getOrNull()
    return commitSecs?.let { it * 1000 } ?: System.currentTimeMillis()
  }
}

// The locks that have test runs in different checkouts on one machine, a worktree's and the main one's, take turns. The
// specs bind fixed ports (TestPorts), so at once, two runs of a task failed each other's with "Address already in use".
//
// Each lock is the operating system's, on a file every checkout shares, and is held by this build's Gradle process:
// it's free once that process has let go of it or is gone, however it ended, so a file left behind blocks nobody. Never
// delete one, which would let two runs each lock a file of their own. A task lets go of its locks as it finishes,
// passed or failed, not at the build's end, so no run waits on one that's waiting itself.
//
// A task takes its locks by calling this as a function of the task, its checkout, and their files, never as a
// TestRunLocks: a daemon that comes back to a version of this script it ran before, as after switching branches, can
// have loaded the class twice, and a cast to the one the task's action knows failed the task.
abstract class TestRunLocks :
  BuildService<BuildServiceParameters.None>,
  (Task, File, List<File>) -> Unit,
  OperationCompletionListener,
  AutoCloseable {
  private class Held(
    val turn: Semaphore,
    val channel: FileChannel,
  )

  // One task of this build at a time opens a lock's file. On Unix, closing any channel on a file drops the locks the
  // whole process holds on it, so a second one, opened by a task that then gave up, would let go of the first's.
  private val turns = ConcurrentHashMap<File, Semaphore>()

  // What each running task holds, by its path
  private val held = ConcurrentHashMap<String, List<Held>>()

  override fun invoke(
    task: Task,
    checkout: File,
    lockFiles: List<File>,
  ) = lockFiles.forEach { acquire(task.path, checkout, it, task.logger) }

  // Takes a lock for a task, waiting for a run that holds it to finish, and says whose run that is.
  private fun acquire(
    taskPath: String,
    checkout: File,
    lockFile: File,
    logger: Logger,
  ) {
    val turn = turns.computeIfAbsent(lockFile) { Semaphore(1) }
    if (!turn.tryAcquire(MAX_WAIT_MINS, TimeUnit.MINUTES))
      throw GradleException("$taskPath waited $MAX_WAIT_MINS minutes for another task of this build to finish")

    var channel: FileChannel? = null
    var locked = false
    try {
      lockFile.parentFile.mkdirs()
      channel = FileChannel.open(lockFile.toPath(), CREATE, READ, WRITE)
      awaitLock(taskPath, channel, logger)
      val holder = "$taskPath in $checkout (Gradle pid $PID, started ${LocalTime.now().format(TIME)})"
      channel.truncate(0)
      channel.write(ByteBuffer.wrap(holder.toByteArray()))
      held.merge(taskPath, listOf(Held(turn, channel))) { before, added -> before + added }
      locked = true
    } finally {
      if (!locked) {
        channel?.close()
        turn.release()
      }
    }
  }

  private fun awaitLock(
    taskPath: String,
    channel: FileChannel,
    logger: Logger,
  ) {
    val start = System.nanoTime()
    var noticeAt = 0L
    // A byte past anything written, so that a run waiting for the lock can read who holds it where locks are mandatory
    while (channel.tryLock(LOCKED_BYTE, 1, false) == null) {
      val waited = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start)
      if (waited >= TimeUnit.MINUTES.toSeconds(MAX_WAIT_MINS))
        throw GradleException("$taskPath waited $MAX_WAIT_MINS minutes for ${holder(channel)}; stop it if it hangs")
      if (waited >= noticeAt) {
        logger.lifecycle("$taskPath is waiting for ${holder(channel)}, which uses the same ports")
        noticeAt = waited + NOTICE_SECS
      }
      Thread.sleep(POLL_MILLIS)
    }
  }

  // What the run that holds the lock wrote, or nothing yet if it has only just taken it
  private fun holder(channel: FileChannel): String {
    val buffer = ByteBuffer.allocate(MAX_HOLDER_BYTES)
    channel.read(buffer, 0)
    return String(buffer.array(), 0, buffer.position()).ifBlank { "a run in another checkout" }
  }

  override fun onFinish(event: FinishEvent) {
    if (event is TaskFinishEvent) release(event.descriptor.taskPath)
  }

  override fun close() = held.keys.toList().forEach(::release)

  private fun release(taskPath: String) =
    held.remove(taskPath).orEmpty().forEach {
      it.channel.close()
      it.turn.release()
    }

  companion object {
    private const val MAX_WAIT_MINS = 20L
    private const val NOTICE_SECS = 60L
    private const val POLL_MILLIS = 500L
    private const val LOCKED_BYTE = Long.MAX_VALUE - 1
    private const val MAX_HOLDER_BYTES = 4096
    private val TIME = DateTimeFormatter.ofPattern("HH:mm")
    private val PID = ProcessHandle.current().pid()
  }
}

interface BuildEvents {
  @get:Inject
  val listeners: BuildEventsListenerRegistry
}

val buildTime = providers.of(CommitTimeValueSource::class) { parameters.repoDir.set(layout.projectDirectory) }
val releaseDate =
  buildTime.map { millis ->
    Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MM/dd/yyyy"))
  }

val basePackage = "io.prometheus"
// The KDoc site's module name, which docs/packages.md's "# Module" heading must match. Not displayName, which inside a
// Project extension is Project.displayName ("root project 'prometheus-proxy'"), so packages.md never reached the site.
val dokkaModuleName = "Prometheus Proxy"
val repoUrl = "https://github.com/pambrose/prometheus-proxy"
val harnessConfigEnv = "HARNESS_CONFIG"
val generatedSourcesDir = "build/generated"
val detektConfigDir = "$projectDir/config/detekt"

// The two Test tasks a run of every spec is split between (configureTestPartitions).
val UNIT_TEST_TASK = "unitTest"
val HARNESS_TEST_TASK = "harnessTest"
val HARNESS_PACKAGE = "io.prometheus.harness."

// Coverage floors enforced by koverVerify; see configureCoverage() for why these values.
val MIN_LINE_COVERAGE_PCT = 95
val MIN_BRANCH_COVERAGE_PCT = 87

// Per-class line coverage floor (the perClass report variant in configureCoverage). The totals above leave a few
// points of headroom that a new, untested class could hide in; this catches it on its own. Set well below the
// lowest measured hand-written class (ProxyHttpConfig, 90.6%) so ordinary churn does not trip it.
val MIN_CLASS_LINE_COVERAGE_PCT = 80

buildConfig {
  packageName(basePackage)
  buildConfigField("String", "APP_NAME", "\"${project.name}\"")
  buildConfigField("String", "APP_VERSION", "\"${project.version}\"")
  buildConfigField("String", "APP_RELEASE_DATE", releaseDate.map { "\"$it\"" })
  buildConfigField("long", "BUILD_TIME", buildTime.map { "${it}L" })

  // The htmx the dashboards serve (configureDashboardHtmx), whose URL carries it, so a browser's year-long cache of one
  // never outlives a change to it.
  buildConfigField("String", "HTMX_VERSION", "\"${libs.versions.htmx.get()}\"")
  // The same for the Simple Icons WebJar the dashboard's brand icons are extracted from (configureDashboardIcons): the
  // URL they are served at carries it, so a browser's year-long cache of one never outlives a change to it.
  buildConfigField("String", "SIMPLE_ICONS_VERSION", "\"${libs.versions.simple.icons.get()}\"")
  // The protoc the gRPC messages are generated with, the oldest protobuf-java they run on (RuntimeLibraries)
  buildConfigField("String", "PROTOC_VERSION", "\"${libs.versions.protoc.get()}\"")
}

// The platforms netty-tcnative-boringssl-static has natives for (see dependencies).
val tcnativeClassifiers = listOf("linux-x86_64", "linux-aarch_64", "osx-x86_64", "osx-aarch_64", "windows-x86_64")

// What the standalone proxy and agent run with, beyond what the library publishes: Logback, their SLF4J provider. It's
// on the main runtime classpath, which the fat JARs take, but not in runtimeElements, which the POM and the Gradle module
// metadata publish, so an app that embeds the agent keeps its own provider (November 23 review, #9): a Logback the agent
// brought displaced it, and had Spring Boot fail to start an app on Log4j2, or ignore its Log4j2 config.
val standaloneRuntimeOnly = configurations.dependencyScope("standaloneRuntimeOnly")
configurations.runtimeClasspath { extendsFrom(standaloneRuntimeOnly.get()) }

dependencies {
  // For the published POM, which holds a Maven app to a kotlin-reflect that runs on the app's kotlin-stdlib, however old:
  // see `kotlinReflect` in libs.versions.toml.
  implementation(libs.kotlin.reflect)
  implementation(libs.kotlinx.serialization)

  implementation(libs.bundles.grpc)
  // Aligns every grpc-java module on libs.versions.toml's grpc. common-utils' grpc-utils brings grpc-netty and
  // grpc-inprocess at the grpc it was built with, and grpc-java's modules must all be the same version.
  implementation(platform(libs.grpc.bom))
  // The rest of gRPC's modules, so the published POM names every one: Maven ignores a dependency's BOM, so a module left
  // out came at the version of a gRPC library the app lists first, such as Firebase's, whose calls then failed beside the
  // agent's grpc-core. grpc-protobuf-lite comes without the protobuf-javalite its POM names, as grpc-protobuf brings it:
  // that one's classes are protobuf-java's, under the same names.
  runtimeOnly(libs.bundles.grpcRuntime)
  runtimeOnly(libs.grpc.protobuf.lite) { exclude(group = "com.google.protobuf", module = "protobuf-javalite") }
  // The executor pool TlsHandshakes gives its negotiator, from grpc-core, which grpc-netty brings only at runtime.
  implementation(libs.grpc.core)
  implementation(libs.bundles.ktor)
  // Raises every Ktor module a Gradle app runs with to the version the agent brings. Without it, Gradle raised only
  // those the agent uses, and an app on Ktor 3.2 or 3.3 answered every routed request with a 500 once it had
  // ktor-server-metrics-micrometer, whose older release calls a function the newer server lacks. Maven ignores a
  // dependency's BOM, so the docs have a Maven app set its Ktor version itself.
  implementation(platform(libs.ktor.bom))
  // Agent and Proxy, both public, extend service-utils' GenericService, so a compiler that sees either needs it, and
  // the guava-utils and Guava it brings at compile scope. api puts it on consumers' compile classpaths (compile scope in
  // the POM); with implementation, a Java build that embeds the agent couldn't compile a call to startAsyncAgent.
  api(libs.common.utils.service)
  implementation(libs.bundles.common.utils)
  implementation(libs.protobuf.kotlin)
  // Declares protobuf-java, and the protobuf-java-util grpc-services brings at 3.x, at the catalog's version, so the
  // published POM pins them for builds that embed the agent: the code protoc generates needs a 4.x runtime. See
  // `protobufJava` in libs.versions.toml.
  runtimeOnly(libs.bundles.protobuf)
  implementation(libs.grpc.kotlin.stub)

  // BoringSSL bindings that let Netty use OpenSSL for TLS instead of the JDK. This artifact holds no native
  // code; the natives come in per-platform classifier jars, for Linux (x86_64, aarch_64), macOS (x86_64, aarch_64),
  // and Windows (x86_64). So the fat JARs, and builds that embed the agent, use OpenSSL on those platforms and fall
  // back to the JDK's TLS elsewhere. Declared to pin the tcnative version (see libs.versions.toml); runtimeOnly because
  // nothing references it at compile time.
  runtimeOnly(libs.netty.tcnative)
  // The natives, at the same version. common-utils' grpc-utils declares them at the tcnative it was built with, and
  // Maven tells a classifier jar apart from the plain one, so without these a Maven build took grpc-utils' natives
  // beside these classes. Gradle resolves every classifier at one version, so they change nothing here.
  tcnativeClassifiers.forEach { runtimeOnly(variantOf(libs.netty.tcnative) { classifier(it) }) }
  // Declares the Netty modules grpc-netty brings at the patched release, so the published POM and Gradle module pin it
  // for builds that embed the agent; the resolution override below changes only this build's own classpaths. And
  // netty-codec, which the agent doesn't use: in 4.2 its classes are in netty-codec-base, and its jar is empty, so it
  // takes the place of the 4.1 one another library brings, whose copies of those classes broke that library's requests.
  runtimeOnly(libs.bundles.netty)

  implementation(libs.annotation.api)
  implementation(libs.jcommander)
  // Agent.startAsyncAgent takes a Typesafe Config, so a compiler that calls it needs the type: api puts it on consumers'
  // compile classpaths (compile scope in the POM).
  api(libs.typesafe.config)
  implementation(libs.prometheus.metrics.core)
  // EmbeddedAgentConfig.Builder.source and MetricsSource.of take a PrometheusRegistry, so a compiler that calls either
  // needs the type: api puts it on consumers' compile classpaths (compile scope in the POM).
  api(libs.prometheus.metrics.model)
  // The text formats the agent writes a registry it serves in-process in (MetricsSource.of). Declared, rather than left
  // to common-utils, which brings it at runtime only, so the published POM names it, at the catalog's version.
  implementation(libs.prometheus.metrics.exposition.textformats)
  // Aligns the Prometheus Java client modules common-utils brings with prometheus-metrics-core; see libs.versions.toml.
  implementation(platform(libs.prometheus.metrics.bom))
  implementation(libs.dropwizard.metrics)
  // Raises the Jackson that Dropwizard metrics-json brings (2.12.7) past its CVEs; see libs.versions.toml. The BOM aligns
  // this build and Gradle consumers, but Maven ignores a dependency's BOM imports, so the `jackson` bundle also declares
  // the modules at the patched version, which is what reaches a Maven build that embeds the agent.
  implementation(platform(libs.jackson.bom))
  runtimeOnly(libs.bundles.jackson)
  implementation(libs.zipkin.brave)

  implementation(libs.kotlin.logging)
  // Utils.setLogLevel sets a level through Logback when the app's SLF4J provider is Logback, which the library leaves to
  // the app; the standalone proxy and agent run with it (standaloneRuntimeOnly), and so do the tests
  compileOnly(libs.logback.classic)
  add(standaloneRuntimeOnly.name, libs.logback.classic)
  // jul-to-slf4j: the fat JARs' launchers install it (routeJulToSlf4j), so gRPC's java.util.logging lines go
  // through Logback; an app that embeds the agent sets up its own JVM's java.util.logging
  implementation(libs.slf4j.jul)

  // The rest of htmx's WebJar, whose sources ScriptTestSupport reads; the dashboards' two files are main resources
  // (configureDashboardHtmx)
  testImplementation(libs.webjar.htmx)
  testImplementation(libs.hdrhistogram)
  testImplementation(libs.kaml)
  testImplementation(libs.logback.classic)
  testImplementation(libs.kotest)
  testImplementation(libs.lincheck)
  testImplementation(libs.mockk)
  testImplementation(libs.prometheus.metrics.exporter.servlet)
  testImplementation(libs.testcontainers)

  // The Ktor plugin's coverage counts in this project's reports, so the coverage floors cover it too. Not the Spring
  // Boot starter's: it's in Java, and its tests run at Spring Boot's versions.
  kover(project(":ktor-plugin"))
}

// Raises every Netty module grpc-netty brings (4.2.17.Final) to the patched release in libs.versions.toml. netty-tcnative
// keeps its own pin there: its classes and the per-platform natives must match, which a Netty BOM would break by
// raising only some of them. Only the `netty` bundle reaches the published POM, so a Netty module on the runtime
// classpath that the bundle doesn't list fails the build instead of reaching embedders unpatched. Jackson gets the same
// check: the jackson-bom raises it on this build's classpaths, but only the `jackson` bundle reaches a Maven embedder.
// So does gRPC, for the same reason, but for grpc-kotlin, which has versions of its own.
// Ktor's server modules get it too, so neither a server plugin the `ktor` bundle doesn't name nor the
// io.ktor:ktor-server umbrella, which brings them all, comes in with a dependency (December 4 audit, #43).
val nettyVersion = libs.versions.netty.get()
// netty-codec brings netty-codec-marshalling and netty-codec-protobuf, at its version. They're not in the bundle, which
// would give embedders the old JBoss Marshalling and protobuf-javanano that netty-codec's POM leaves out of them.
val pinnedNettyModules =
  libs.bundles.netty.get().map { it.module.name }.toSet() + setOf("netty-codec-marshalling", "netty-codec-protobuf")
val pinnedGrpcModules =
  (libs.bundles.grpc.get() + libs.bundles.grpcRuntime.get()).map { it.module.name }.toSet() +
    setOf("grpc-bom", "grpc-core", "grpc-protobuf-lite", "grpc-kotlin-stub")
val pinnedJacksonModules = libs.bundles.jackson.get().map { it.module.name }.toSet()
val pinnedKtorModules = libs.bundles.ktor.get().map { it.module.name }.toSet()
configurations.configureEach {
  val isRuntimeClasspath = name == "runtimeClasspath"
  resolutionStrategy.eachDependency {
    if (requested.group == "io.netty" && !requested.name.startsWith("netty-tcnative")) {
      check(!isRuntimeClasspath || requested.name in pinnedNettyModules) {
        "${requested.module} is on the runtime classpath but not in the netty bundle in libs.versions.toml"
      }
      useVersion(nettyVersion)
      because("grpc-netty 1.86.0's Netty 4.2.17.Final has CVE-2026-93492")
    }
    if (isRuntimeClasspath && requested.group == "io.grpc") {
      check(requested.name in pinnedGrpcModules) {
        "${requested.module} is on the runtime classpath but not named in the published POM; see " +
          "grpcRuntime in libs.versions.toml"
      }
    }
    if (isRuntimeClasspath && requested.group.startsWith("com.fasterxml.jackson") && requested.name != "jackson-bom") {
      check(requested.name in pinnedJacksonModules) {
        "${requested.module} is on the runtime classpath but not in the jackson bundle in libs.versions.toml"
      }
    }
    if (isRuntimeClasspath && requested.group == "io.ktor" && requested.name.startsWith("ktor-server")) {
      check(requested.name.removeSuffix("-jvm") in pinnedKtorModules) {
        "${requested.module} is on the runtime classpath but not in the ktor bundle in libs.versions.toml"
      }
    }
  }
}

// jackson-annotations has had no patch number since Jackson 2.20 (2.23, not 2.23.0), so the `jackson` bundle declares it
// at its own version, which has to stay `jackson`'s major.minor, the one the jackson-bom gives it.
check(libs.versions.jacksonAnnotations.get() == libs.versions.jackson.get().substringBeforeLast('.')) {
  "jacksonAnnotations in libs.versions.toml should be the major.minor of jackson"
}

configureKotlin()
configureTesting()
configureLlmEvalsCheck()
configureDotEnv()
configureTestEnvironment()
configureTestRunLocks()
configureGrpc()
configureDashboardIcons()
configureDashboardHtmx()
configureAdvisories()
configureSettingsSchema()
configureJars()
configureDokka()
configurePublishing()
configureKotlinter()
configureDetekt()
configureCoverage()
configureVersions()

@OptIn(ExperimentalKotlinGradlePluginApi::class)
fun Project.configureKotlin() {
  // taskinfo backs only `make tibuild` (its ti* tasks). Applying it on every build surfaced its call to
  // Project.getProperties, deprecated for removal in Gradle 10, as a build problem, so it loads only when a ti* task
  // is requested -- and never inside IntelliJ sync.
  val taskinfoRequested = gradle.startParameter.taskNames.any { it.substringAfterLast(':').startsWith("ti") }
  if (taskinfoRequested && !providers.systemProperty("idea.sync.active").isPresent) {
    apply(plugin = libs.plugins.taskinfo.get().pluginId)
  }

  tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
  }

  // No Java source uses its own source set's Kotlin classes: main's are the generated protobuf and gRPC classes and
  // ConfigVals, and test's are the docs' Java examples, which use only main's classes. The Kotlin plugin still puts each
  // source set's Kotlin classes on its Java compile's classpath, so each Java compile waited for the Kotlin one, about
  // 45s in CI's build job. Without them the two run at once; kotlinc reads the Java sources, so it never waited on javac.
  // Set once every project is evaluated, since the Kotlin plugin adds its classes in a configure action of its own that
  // would otherwise run after this one.
  // The classes and testClasses lifecycle tasks reached their Kotlin compiles only through the Java ones, so they depend
  // on them directly; the tasks that read the classes, the tests and the jars among them, find them through the source
  // sets' outputs either way.
  gradle.projectsEvaluated {
    tasks.named<JavaCompile>("compileJava") { classpath = sourceSets.main.get().compileClasspath }
    tasks.named<JavaCompile>("compileTestJava") { classpath = sourceSets.test.get().compileClasspath }
  }
  tasks.named("classes") { dependsOn("compileKotlin") }
  tasks.named("testClasses") { dependsOn("compileTestKotlin") }

  tasks.named("build") {
    mustRunAfter("clean")
  }

  tasks.wrapper {
    gradleVersion = libs.versions.gradle.wrapper.get()
    distributionType = Wrapper.DistributionType.BIN
  }

  idea {
    module {
      isDownloadSources = true
      isDownloadJavadoc = true
    }
  }

  kotlin {
    jvmToolchain(libs.versions.jvm.get().toInt())

    sourceSets.all {
      listOf(
        "kotlin.time.ExperimentalTime",
        "kotlin.contracts.ExperimentalContracts",
        "kotlin.ExperimentalUnsignedTypes",
        "kotlinx.coroutines.ExperimentalCoroutinesApi",
        "kotlinx.coroutines.InternalCoroutinesApi",
        "kotlinx.coroutines.DelicateCoroutinesApi",
        "kotlin.concurrent.atomics.ExperimentalAtomicApi",
      ).forEach {
        languageSettings.optIn(it)
      }
    }

    // Run the unused-return-value checker, on by default since Kotlin 2.5, over production code only. Tests discard
    // results on purpose, such as runCatching's in their cleanup, so in the test source set it emits only
    // false-positive warnings.
    returnValueCheckerMode = ReturnValueCheckerMode.Check
    returnValueCheckerModeForTests = ReturnValueCheckerMode.Disabled
  }

  tasks.withType<KotlinCompile>().configureEach {
    val isMainCompile = name == "compileKotlin"
    compilerOptions {
      // Collection literals are a language-wide opt-in, so enable them for every
      // Kotlin source set (main + test) rather than per-task.
      freeCompilerArgs.addAll("-Xcollection-literals")

      // The published code runs on the kotlin-stdlib an app's dependency management sets, as old as 2.2 under the
      // oldest Spring Boot the starter supports (spring-boot-oldest). At the compiler's own API version, Kotlin 2.5
      // compiles suspend calls to stdlib classes 2.2 lacks, and the agent fails its first scrape there
      // (oldestSpringBootTest). Kotlin warns that API version 2.2 is deprecated; raising it means raising that floor.
      if (isMainCompile) apiVersion = KotlinVersion.KOTLIN_2_2
    }
  }
}

fun Project.configureTesting() {
  val testConfigFiles = testConfigFiles()
  val checkedFiles = checkedFiles()

  val kotestTags = kotestTags()
  val runsLoadHarness = runsLoadHarness()

  tasks.withType<Test>().configureEach {
    // Kotest runs on the JUnit Platform
    useJUnitPlatform()

    // Main code compiles for Java 17 (`jvm` in libs.versions.toml), the floor the published artifact supports, but
    // the tests run on Java 25 (`testJvm`), the runtime the Docker images ship.
    javaLauncher.set(
      javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(libs.versions.testJvm.get())) },
    )

    // Once C2 compiles a cast that keeps failing, HotSpot throws a preallocated ClassCastException with no message
    // there, and MockK, which reads the target class from the message to record a call through an extension property
    // (`call.request.origin`), fails: ProxyHttpConfigTest's specs did, after enough earlier specs made Ktor's getter hot.
    jvmArgs("-XX:-OmitStackTraceInFastThrow")

    val harnessConfig =
      providers.gradleProperty("harnessConfig").orNull
        ?: providers.environmentVariable(harnessConfigEnv).orNull
    harnessConfig?.let { environment(harnessConfigEnv, it) }

    // Gradle doesn't count a Test task's environment among its inputs, and BuildConfig is the same for every build of a
    // commit, so the tests can be up to date or come from the build cache: a result from one harness profile would be
    // reused for another, and the container specs' SKIPPED placeholders for a run that enables them. The profile is an
    // input, and so is whether the container specs run; a run that enables them always runs, since they test Docker
    // images Gradle can't see.
    inputs.property(harnessConfigEnv, harnessConfig.orEmpty())

    // The agent AgentConformanceTest runs, a program that wraps another implementation of it, in place of the JVM's own
    // (docs/AGENT_PROTOCOL.md): `./gradlew harnessTest --tests '*AgentConformanceTest' -PconformanceAgent=<program>`.
    val conformanceAgent = providers.gradleProperty("conformanceAgent").orNull
    if (conformanceAgent != null && name != UNIT_TEST_TASK) {
      systemProperty("conformanceAgent", conformanceAgent)
      providers.gradleProperty("conformanceLeavesOut").orNull?.also { systemProperty("conformanceLeavesOut", it) }
      alwaysRun("the conformance suite runs a program whose sources, or libraries, aren't inputs")
    }

    // Nor does it count the files a spec opens, only the classpath, so a change that edited only a workflow, the
    // Makefile, or docs/TESTING.md passed on the result of the run before it, up to date, or from the build cache after
    // a clean. The files the specs read are inputs of the tasks that run those specs; the docs, CI, and demo files only
    // of unitTest (and test), so an edit to them doesn't rerun the harness specs.
    inputs.files(testConfigFiles).withPropertyName("testConfigFiles").withPathSensitivity(PathSensitivity.RELATIVE)
    if (name != HARNESS_TEST_TASK)
      inputs.files(checkedFiles).withPropertyName("checkedFiles").withPathSensitivity(PathSensitivity.RELATIVE)

    val runContainerTests = providers.environmentVariable("RUN_CONTAINER_TESTS").orNull == "true"
    inputs.property("runContainerTests", runContainerTests)
    if (runContainerTests) {
      alwaysRun("the container specs test Docker images, which aren't inputs")
      // The images are built from the fat JARs, so the specs never test stale ones.
      dependsOn("agentJar", "proxyJar")
      // A run of only the container specs runs several at a time (ContainerTestsConfig); one with any other spec
      // doesn't, since those share the JVM's default registry and log capture. harnessTest never does: it holds only
      // the harness specs, which share fixed ports.
      if (name != HARNESS_TEST_TASK && testsOnlyContainerSpecs()) {
        systemProperty("kotest.framework.config.fqn", "io.prometheus.containers.support.ContainerTestsConfig")
      }
    }

    systemProperty("kotest.tags", kotestTags)

    // The load harness (io.prometheus.load) runs the proxy's fat JAR in a process of its own, beside agent farms
    // launched from the test classpath, so the JAR must be current, and, like the container specs, it always runs: the
    // processes it measures, and the LOAD_* variables that size them, aren't inputs Gradle can see. This JVM is the
    // harness's load generator, so it runs without the coroutines' debug mode, which assertions, on in every Test task,
    // turn on, and which renames a thread each time a coroutine resumes on it, twice a scrape or more.
    if (runsLoadHarness) {
      alwaysRun("the load harness measures processes, which aren't inputs")
      dependsOn("proxyJar")
      systemProperty("kotlinx.coroutines.debug", "off")
    }

    // Scale the test JVM heap to the harness load. LARGE+ generates multi-MB scrape payloads
    // and runs them through 2000+ sequential calls; the default 512m heap OOMs in bodyAsText().
    // Only the harness specs read the profile, so unitTest, which runs beside harnessTest, keeps 1g: given the profile's
    // heap too, the two JVMs could take 32g at XXLARGE.
    // An explicit -PtestMaxHeapSize=… (or TEST_MAX_HEAP_SIZE env var) overrides the load-based default —
    // useful for large `make scaling-tests` runs, which can hold thousands of scrape bodies at once.
    val testMaxHeapOverride =
      providers.gradleProperty("testMaxHeapSize").orNull
        ?: providers.environmentVariable("TEST_MAX_HEAP_SIZE").orNull
    val harnessHeap =
      when (if (name == UNIT_TEST_TASK) null else harnessConfig?.uppercase()) {
        "XXLARGE" -> "16g"
        "XLARGE" -> "4g"
        "LARGE" -> "2g"
        else -> "1g"
      }
    // The load harness's driver holds a latency histogram per step and up to thousands of scrape bodies in flight.
    maxHeapSize = testMaxHeapOverride ?: if (runsLoadHarness) "2g" else harnessHeap

    // Each test's result and a failure's full stack trace, but not what the specs write to stdout or stderr
    testLogging {
      events(TestLogEvent.PASSED, TestLogEvent.SKIPPED, TestLogEvent.FAILED)
      exceptionFormat = TestExceptionFormat.FULL
      showStandardStreams = false
    }
  }

  // Kover's agent counts every line the load generator runs, which slows it as it measures, for coverage no report wants.
  if (runsLoadHarness)
    kover {
      currentProject { instrumentation { disabledForTestTasks.addAll("test", UNIT_TEST_TASK, HARNESS_TEST_TASK) } }
    }

  configureTestPartitions()
}

// Kotest tag expression. The default leaves out the slow Lincheck specs and the load harness; `make lincheck-tests`
// passes -PkotestTags=Lincheck to run only the first, `make load-tests` -PkotestTags=Load the second.
fun Project.kotestTags(): String = providers.gradleProperty("kotestTags").getOrElse("!Lincheck & !Load")

fun Project.runsLoadHarness(): Boolean = Regex("""(^|[^!\w])Load\b""").containsMatchIn(kotestTags())

// Has this task run whenever it's asked for, never up to date or from the build cache, for a [reason] Gradle can't see.
fun Test.alwaysRun(reason: String) {
  outputs.upToDateWhen { false }
  outputs.cacheIf(reason) { false }
}

// The variables a .env file in the project directory sets, a developer's own, which git ignores, for the Test and
// JavaExec tasks. Each line but a blank one or a # comment is a NAME=value, split at its first =. It's read through a
// provider, so the configuration cache is rebuilt when the file changes, and after configureTesting, so its values win.
fun Project.configureDotEnv() {
  val dotEnv = providers.fileContents(layout.projectDirectory.file(".env")).asText.orNull ?: return
  val vars =
    dotEnv
      .lines()
      .map { it.trim() }
      .filter { it.isNotEmpty() && !it.startsWith("#") }
      .mapNotNull { line ->
        val idx = line.indexOf('=')
        if (idx > 0) line.substring(0, idx).trim() to line.substring(idx + 1).trim() else null
      }.toMap()

  tasks.withType<Test>().configureEach { environment(vars) }
  tasks.withType<JavaExec>().configureEach { environment(vars) }
}

// Leaves the variables an agent or a proxy reads, EnvVars', those fromEnvironment() reads, EnvironmentSetting's, and
// those it shares with other programs, HttpProxyVariable's, out of every Test task's environment, the subprojects' too,
// whether a .env or the shell sets them: the options read them ahead of a config, so a developer's own settings failed
// the specs that check what a config gives, or had them skipped. Those the Makefile takes from the environment (?=) are
// left out too: make gives a variable on its command line to all it runs, so `make release RELEASE_BRANCH=master` gave
// it to the specs that run make themselves, which failed.
// It's done as the task starts, not as it's configured, when reading the environment would store all of it in the
// configuration cache, for every later run. The names come from the enums' sources and the Makefile, so a new one is
// left out too, and the specs get them as a system property, for EnvVarsTest to check.
fun Project.configureTestEnvironment() {
  fun namesIn(
    path: String,
    entry: String,
  ): Provider<List<String>> =
    providers
      .fileContents(layout.projectDirectory.file(path))
      .asText
      .map { text -> Regex(entry, RegexOption.MULTILINE).findAll(text).map { it.groupValues[1] }.toList() }

  val sources = "src/main/kotlin/io/prometheus"
  val names =
    namesIn("$sources/common/EnvVars.kt", "^  ([A-Z][A-Z0-9_]+)(?:\\(.*\\))?,$")
      .zip(namesIn("$sources/agent/EnvironmentSetting.kt", "^  [A-Z]+\\(\"([A-Z_]+)\",")) { own, embedded ->
        own + embedded
      }
      // Each read in capitals and in lower case, as other programs read them
      .zip(namesIn("$sources/agent/HttpProxyVariable.kt", "^  ([A-Z_]+),$")) { read, shared ->
        read + shared + shared.map { it.lowercase() }
      }
      .zip(namesIn("Makefile", "^([A-Z_]+) \\?= ")) { read, make -> read + make }
      // Where make passes its command line's variables on too
      .map { it + listOf("MAKEFLAGS", "MAKELEVEL", "MFLAGS") }

  allprojects {
    tasks.withType<Test>().configureEach {
      doFirst {
        val removed = names.get().toSet()
        with(this as Test) {
          setEnvironment(environment.filterKeys { it !in removed })
          systemProperty("removedEnvVars", removed.joinToString(","))
        }
      }
    }
  }
}

// Has each Test task, the subprojects' too, take its locks (TestRunLocks) as it starts, so a task that's up to date
// never waits. The specs get the lock files as a system property, for TestRunLocksTest to check that they're held.
fun Project.configureTestRunLocks() {
  val service = gradle.sharedServices.registerIfAbsent("testRunLocks", TestRunLocks::class) {}
  objects.newInstance<BuildEvents>().listeners.onTaskCompletion(service)
  // Not as a TestRunLocks, as its comment says
  val locks: Provider<out BuildService<*>> = service
  // Not Gradle's own home, which a build can be given another of (-g)
  val lockDir = providers.systemProperty("user.home").map { File(it, ".gradle/prometheus-proxy-tests") }
  val checkout = rootDir
  val root = this

  allprojects {
    val lockNames: (String) -> List<String> = { task -> if (this == root) root.testRunLocks(task) else listOf(name) }
    tasks.withType<Test>().configureEach {
      val names = lockNames(name)
      val lockFiles = lockDir.map { dir -> names.map { dir.resolve("$it.lock") } }
      usesService(locks)
      doFirst {
        @Suppress("UNCHECKED_CAST")
        val takeLocks = locks.get() as (Task, File, List<File>) -> Unit
        takeLocks(this, checkout, lockFiles.get())
        (this as Test).systemProperty("testRunLocks", lockFiles.get().joinToString(File.pathSeparator))
      }
    }
  }
}

// The locks a Test task of the root project takes, always in this order. harnessTest and unitTest run at once and bind
// different ports, so each has its own; test, when it isn't split between them, takes that of each whose specs the
// command line can name. The Lincheck specs and the load harness have ports of their own, and a run of either is long,
// so it keeps only another of its kind waiting. The container specs bind no fixed port.
fun Project.testRunLocks(taskName: String): List<String> {
  val named = namedSpecs()
  return when {
    runsLoadHarness() -> listOf("load")
    kotestTags() == "Lincheck" -> listOf("lincheck")
    taskName == HARNESS_TEST_TASK || taskName == UNIT_TEST_TASK -> listOf(taskName)
    testsOnlyContainerSpecs() -> emptyList()
    named.isNotEmpty() && named.all { it.startsWith(HARNESS_PACKAGE) } -> listOf(HARNESS_TEST_TASK)
    named.isNotEmpty() && named.none(::canNameHarnessSpec) -> listOf(UNIT_TEST_TASK)
    else -> listOf(HARNESS_TEST_TASK, UNIT_TEST_TASK)
  }
}

// Whether a --tests pattern could match a harness spec: not one that starts with another package, up to any wildcard.
fun canNameHarnessSpec(pattern: String): Boolean {
  val start = pattern.substringBefore('*')
  val startsWithPackage = '.' in start && start.first().isLowerCase()
  return !startsWithPackage || start.startsWith(HARNESS_PACKAGE) || HARNESS_PACKAGE.startsWith(start)
}

// The files outside the source sets that the specs read, by the tasks whose specs read them (configureTesting); see
// "Test Inputs" in docs/TESTING.md. A directory is taken whole, so a spec that reads a new file in it is covered.

// The test configs and TLS certificates the harness specs and others load.
fun Project.testConfigFiles(): FileCollection = files(fileTree("config/test-configs"), fileTree("testing"))

// What the specs that check the docs, CI, and demos against the code read: misc/, TestingGuideTest among them, and
// TestPortsTest. Not the code and test reviews, which no spec reads, or what a demo's build, its Python, or demo.sh
// writes.
// ReleaseCheckTest checks that every file release-check reads is here.
fun Project.checkedFiles(): FileCollection =
  files(
    "Makefile",
    "README.md",
    "CHANGELOG.md",
    "RELEASE_NOTES.md",
    "AGENTS.md",
    "llms.txt",
    "gradle.properties",
    "settings.gradle.kts",
    // The build scripts, whose signing ReleaseCheckTest checks, and the wrapper's checksum, which CiHygieneTest does
    "build.gradle.kts",
    "spring-boot-starter/build.gradle.kts",
    "ktor-plugin/build.gradle.kts",
    // The versions held back on purpose, which CiHygieneTest checks
    "gradle/libs.versions.toml",
    "gradle/wrapper/gradle-wrapper.properties",
    "config/config.conf",
    // The release skill, which release-check reads for the version, and ReleaseCheckTest for its list of bumped files.
    ".claude/skills/publishing-release/SKILL.md",
    // The plugin users' coding assistants install, and the marketplace that lists it, which AgentSkillTest checks.
    ".claude-plugin/marketplace.json",
    // The evals' results, which `claude plugin eval` writes and no spec reads.
    fileTree("plugins") { exclude("**/evals/results/**") },
    fileTree(".github"),
    fileTree("docs") { exclude("**/*_REVIEW_*.md") },
    fileTree("website/prometheus-proxy/docs"),
    "website/prometheus-proxy/zensical.toml",
    fileTree("demos") {
      exclude("**/build/**", "**/.gradle/**", "**/.kotlin/**", "**/target/**", "**/__pycache__/**", "*/docker/.env*")
    },
    fileTree("charts"),
    fileTree("examples"),
    // The nginx example, whose Dockerfile CiHygieneTest checks
    fileTree("nginx"),
    fileTree("etc"),
    fileTree("grafana"),
    fileTree("bin"),
    fileTree("logback"),
    fileTree("src/shadow/resources"),
    // The Lean models, whose copies of the Kotlin they model LeanModelTest checks, but not Lake's build files
    fileTree("specs/lean") { exclude(".lake/**") },
    // The sources' text, which some specs scan, comments and KDoc included, the docs site's snippet files beside the
    // test sources, which nothing compiles, and the subprojects', whose specs and port constants are checked too.
    fileTree("src/main/kotlin"),
    fileTree("src/test/kotlin"),
    fileTree("src/test/java"),
    // The pages the dashboards' script tests run the scripts on, which ScriptFixturesTest holds to what the proxy renders.
    fileTree("src/test/js/fixtures"),
    fileTree("ktor-plugin/src"),
    fileTree("spring-boot-starter/src"),
    // The Go agent's, whose retryable causes AgentProtocolDocTest checks, and whose docs GoAgentDocsTest does, with the
    // files the load harness's Go farm shares with FarmCommandTest and AgentFarmTest
    fileTree("go") { include("**/*.go", "README.md", "go.mod", "**/testdata/**") },
    // The Rust agent's, for AgentProtocolDocTest, RustAgentDocsTest, and RustReleaseTest, but not what cargo builds
    fileTree("rust") { include("src/**/*.rs", "examples/**/*.rs", "README.md", "Cargo.toml", "Cargo.lock") },
  )

// The harness specs bind fixed ports (TestPorts' HARNESS_* ports, and each spec's own), so they run one at a time; the
// other specs bind none of theirs, which TestPortsTest checks. A run of every spec therefore splits them between two
// Test tasks, unitTest and harnessTest, which Gradle runs at the same time, each in a JVM of its own, so neither shares
// the default registry or a log capture with the other. test runs neither itself, only both, so `./gradlew test`, check,
// build, and the Kover tasks still run every spec. A run that names specs with --tests, as IntelliJ's do, or excludes
// test with -x test, leaves test as it was: the specs it runs, in one JVM, or none. Either partition can still be named
// on its own, filtered or not, as `./gradlew unitTest --tests …` is.

// The specs the command line names with --tests, in either form Gradle takes: `--tests X` and `--tests=X`.
fun Project.namedSpecs(): List<String> =
  gradle.startParameter.taskRequests.flatMap { request ->
    request.args.zipWithNext().filter { (option, _) -> option == "--tests" }.map { (_, spec) -> spec } +
      request.args.filter { it.startsWith("--tests=") }.map { it.removePrefix("--tests=") }
  }

// Whether the command line names specs, and every one it names is a container spec, as `make container-tests`,
// `make scaling-tests`, and container-tests.yml do.
fun Project.testsOnlyContainerSpecs(): Boolean {
  val named = namedSpecs()
  return named.isNotEmpty() && named.all { it.startsWith("io.prometheus.containers.") }
}

// Checks what the coding agent wrote in the newest eval pass (`make llm-evals-check`); see "LLM Eval Check" in
// docs/TESTING.md. It runs from the project directory, where the checks read the checkout, and takes `--args`.
fun Project.configureLlmEvalsCheck() {
  tasks.register<JavaExec>("llmEvalsCheck") {
    description = "Checks what the newest eval pass's coding agents wrote: settings, compiles, Helm, and promtool."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("io.prometheus.evals.LlmEvalsCheckKt")
    workingDir = projectDir
    javaLauncher.set(
      javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(libs.versions.testJvm.get())) },
    )
  }
}

fun Project.configureTestPartitions() {
  // Partitioned by class file, which picks the specs Gradle hands Kotest, rather than by test filter: Kotest takes a
  // filter's include patterns and ignores its excludes, so an excluding filter ran every spec.
  val harnessClasses = "io/prometheus/harness/**"
  val testSourceSet = sourceSets.test.get()

  fun registerPartition(
    name: String,
    description: String,
    selectClasses: Test.() -> Unit,
  ) = tasks.register<Test>(name) {
    this.description = description
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    testClassesDirs = testSourceSet.output.classesDirs
    classpath = testSourceSet.runtimeClasspath
    useJUnitPlatform()
    selectClasses()
  }

  val unitTest = registerPartition(UNIT_TEST_TASK, "Runs every spec outside the harness.") { exclude(harnessClasses) }
  val harnessTest =
    registerPartition(HARNESS_TEST_TASK, "Runs the harness specs, one at a time.") { include(harnessClasses) }

  val testExcluded = gradle.startParameter.excludedTaskNames.any { it == "test" || it == ":test" }
  if (namedSpecs().isNotEmpty() || testExcluded) {
    // test runs as it is. The Kover tasks leave the partitions out, as they'd otherwise run them whole: `./gradlew
    // build -x test` would run every spec.
    kover { currentProject { instrumentation { disabledForTestTasks.addAll(UNIT_TEST_TASK, HARNESS_TEST_TASK) } } }
    return
  }

  tasks.test {
    enabled = false
    dependsOn(unitTest, harnessTest)
  }
  // Kover leaves a disabled Test task out of its reports anyway; this says so.
  kover { currentProject { instrumentation { disabledForTestTasks.add("test") } } }
}

fun Project.configureGrpc() {
  protobuf {
    protoc {
      artifact = "com.google.protobuf:protoc:${libs.versions.protoc.get()}"
    }
    plugins {
      id("grpc") {
        artifact = "io.grpc:protoc-gen-grpc-java:${libs.versions.grpc.get()}"
      }
      id("grpckt") {
        artifact = "io.grpc:protoc-gen-grpc-kotlin:${libs.versions.gengrpc.get()}:jdk8@jar"
      }
      id("kotlin")
    }
    generateProtoTasks {
      all().forEach { task ->
        task.plugins {
          id("kotlin")
          id("grpc")    // Generate Java gRPC classes
          id("grpckt")  // Generate Kotlin gRPC using the custom plugin from library
        }
      }
    }
  }
}

// The services the WebJars' extraction uses, injected, since its sources are read after configuration, when the
// configuration cache leaves no Project to call.
interface WebJarServices {
  @get:Inject
  val archives: ArchiveOperations
}

// Has the task extract<Name> copy files out of a WebJar into the main resources: files gives each one's path in the
// WebJar, and the resource path it's copied to. The WebJar is resolved without its dependencies, through configurations
// of its own, one to declare it in and one to resolve it with, which nothing extends or publishes, so it reaches neither
// the runtime classpath, the POM, nor the fat JARs; only these files do. A bump that drops one fails here.
fun Project.extractFromWebJar(
  name: String,
  webJar: Provider<MinimalExternalModuleDependency>,
  files: Map<String, String>,
) {
  // As text, since the configuration cache can't store a dependency
  val coordinates = "${webJar.get()}"
  val outputDir = layout.buildDirectory.dir("generated/$name")
  val archives = objects.newInstance<WebJarServices>().archives
  val declared = configurations.dependencyScope(name)
  val resolved =
    configurations.resolvable("${name}Classpath") {
      extendsFrom(declared.get())
      isTransitive = false
    }
  dependencies.add(declared.name, webJar)

  val extract =
    tasks.register<Sync>("extract${name.replaceFirstChar { it.uppercase() }}") {
      description = "Extracts the files the dashboards serve from $coordinates."
      from(resolved.map { jars -> jars.map { archives.zipTree(it) } }) {
        include(files.keys)
        eachFile { path = files.getValue(path) }
      }
      into(outputDir)
      includeEmptyDirs = false
      doLast {
        val missing = files.filterValues { !outputDir.get().file(it).asFile.isFile }.keys
        check(missing.isEmpty()) { "$coordinates has no $missing" }
      }
    }

  sourceSets.main { resources.srcDir(extract) }
}

fun Project.configureDashboardIcons() {
  // The brand marks the dashboard's Links column can show, by Simple Icons slug: one for each LinkIcon, which reads
  // each from the resource path below. PathLinkTest fails on a LinkIcon whose mark isn't on the classpath. Simple Icons
  // removes brands in major versions, and a mark missing from the classpath would leave its links blank.
  val slugs = listOf("prometheus", "grafana")
  val icons = "META-INF/resources/webjars/simple-icons/${libs.versions.simple.icons.get()}/icons"
  extractFromWebJar(
    "dashboardIcons",
    libs.webjar.simple.icons,
    slugs.associate { "$icons/$it.svg" to "io/prometheus/proxy/dashboard/icons/$it.svg" },
  )
}

// The two htmx files the dashboards serve (DashboardServer.ASSETS). Copied, not a dependency, since an app that embeds
// the agent and serves htmx's WebJar itself has one version of it on its class path: the agent's took the place of the
// app's, whose pages then asked for scripts that weren't there, or the app's of the agent's.
fun Project.configureDashboardHtmx() {
  val dist = "META-INF/resources/webjars/htmx.org/${libs.versions.htmx.get()}/dist"
  val resourceDir = "io/prometheus/dashboard/htmx"
  extractFromWebJar(
    "dashboardHtmx",
    libs.webjar.htmx,
    mapOf(
      "$dist/htmx.min.js" to "$resourceDir/htmx.min.js",
      // htmx 4 ships its WebSocket extension in the same WebJar.
      "$dist/ext/hx-ws.min.js" to "$resourceDir/hx-ws.min.js",
    ),
  )
}

// `make advisories` checks what the projects ship as dependencies, and htmx is shipped as two resources.
fun Project.configureAdvisories() {
  advisories { library("${libs.webjar.htmx.get()}") }
}

// The agent and the proxy warn at startup about each key of their config section that config/config.conf doesn't
// declare (SettingsSchema), so the jar carries that schema, the one ConfigVals is generated from, never a second list.
fun Project.configureSettingsSchema() {
  val copySettingsSchema =
    tasks.register<Sync>("copySettingsSchema") {
      description = "Copies config/config.conf into the main resources as the settings schema."
      from("config/config.conf") {
        into("io/prometheus/common")
        rename { "settings-schema.conf" }
      }
      into(layout.buildDirectory.dir("generated/settings-schema"))
    }

  sourceSets.main { resources.srcDir(copySettingsSchema) }
}

fun Project.configureJars() {
  // Disable the default shadowJar; we publish the standard Maven jar and
  // ship the two named fat jars below.
  tasks.shadowJar {
    enabled = false
  }

  // The Shadow plugin still adds its shadowRuntimeElements variant to the java component. Published, it had no files,
  // so a Gradle consumer that asked for shadowed or embedded bundling selected it and got nothing on its classpath.
  components.named<AdhocComponentWithVariants>("java") {
    withVariantsFromConfiguration(configurations["shadowRuntimeElements"]) { skip() }
  }

  val mainOutput = sourceSets.main.get().output
  val runtimeClasspath = configurations.runtimeClasspath

  // Under ShadowJar's default EXCLUDE duplicates strategy, mergeServiceFiles() loses
  // entries when multiple JARs ship a same-named META-INF/services file — the fat JAR
  // then lacks grpc-core's DnsNameResolverProvider and the gRPC client defaults to the
  // `unix` scheme on any non-IP hostname. The filesMatching() block below fixes the
  // merge itself; the static service files under src/shadow/resources additionally
  // pin the critical grpc providers as a guard against future Shadow regressions.
  // logback.xml is there too: in the published library jar, it would replace the logging config of the application
  // that embeds the agent. Kept out of src/main/resources so the published Maven jar is clean.
  val shadowResources = file("src/shadow/resources")

  // The NOTICE and license files the transformers below merge. Matched exactly, since a path let through as INCLUDE
  // that no transformer takes ends up in the JAR once per dependency that ships it.
  val noticePaths = listOf("META-INF/NOTICE", "META-INF/NOTICE.txt", "META-INF/NOTICE.md", "META-INF/notice.md")
  val licensePaths =
    listOf("META-INF/LICENSE", "META-INF/LICENSE.txt", "META-INF/LICENSE.md", "LICENSE", "LICENSE.txt", "LICENSE.md")

  fun ShadowJar.configureFatJar(archiveName: String, mainClass: String) {
    archiveFileName.set(archiveName)
    // Enable-Native-Access gives the jar's classes native access under java -jar, which Java 22 and later honor and
    // older JDKs ignore, so every launcher runs without Java 24's restricted-method warning and no flag to pass.
    manifest { attributes("Main-Class" to mainClass, "Enable-Native-Access" to "ALL-UNNAMED") }
    mergeServiceFiles()
    // First-wins kept one dependency's NOTICE and one LICENSE of each name, where the Apache License's section 4(d)
    // requires every NOTICE, and MIT and the like require their own license text (October #40). Every NOTICE is
    // merged into META-INF/NOTICE, and every license text follows the project's own in META-INF/LICENSE.
    transform<ApacheNoticeResourceTransformer> {
      projectName.set("prometheus-proxy")
      organizationName.set("Paul Ambrose")
      organizationURL.set("https://github.com/pambrose/prometheus-proxy")
      inceptionYear.set("2017")
    }
    transform<MergeLicenseResourceTransformer> {
      artifactLicense.set(rootProject.layout.projectDirectory.file("LICENSE.txt"))
    }
    // ShadowJar's default DuplicatesStrategy (EXCLUDE) drops duplicate entries before the
    // merging transformers run, so allow duplicates through on the transformer-matched
    // paths only; everything else keeps first-wins EXCLUDE semantics.
    filesMatching(buildList {
      addAll(listOf("META-INF/services/**", "META-INF/*.kotlin_module"))
      addAll(noticePaths)
      addAll(licensePaths)
    }) {
      duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    from(mainOutput)
    from(shadowResources)
    configurations.add(runtimeClasspath)
  }

  val agentJar = tasks.register<ShadowJar>("agentJar") {
    configureFatJar("prometheus-agent.jar", "io.prometheus.agent.AgentLauncher")
  }

  val proxyJar = tasks.register<ShadowJar>("proxyJar") {
    configureFatJar("prometheus-proxy.jar", "io.prometheus.proxy.ProxyLauncher")
  }

  tasks.named("assemble") {
    dependsOn(agentJar, proxyJar)
  }
}

fun Project.configureDokka() {
  dokka {
    moduleName.set(dokkaModuleName)

    dokkaPublications.html {
      outputDirectory.set(layout.buildDirectory.dir("dokka/html"))
    }

    pluginsConfiguration.html {
      homepageLink.set(repoUrl)
      footerMessage.set(dokkaModuleName)
    }

    dokkaSourceSets.main {
      documentedVisibilities(VisibilityModifier.Public)

      // The module's and packages' descriptions. A source set's includes, since a publication's are for a multi-module
      // page, which a single module has none of.
      includes.from("docs/packages.md")

      // Agent and Proxy extend common-utils' AbstractGenericService, whose private dropwizardExports field has a type from
      // a runtime-only dependency, DropwizardExports, which the compile classpath Dokka reads lacks. Nothing public
      // names it, so this is only for Dokka; drop it once common-utils types the field by an interface (MultiCollector).
      classpath.from(configurations.runtimeClasspath)

      perPackageOption {
        matchingRegex.set("io\\.prometheus\\.grpc.*")
        suppress.set(true)
      }

      suppressedFiles.from("src/main/java/io/prometheus/common/ConfigVals.java")

      sourceLink {
        localDirectory.set(file("src/main/kotlin"))
        remoteUrl("$repoUrl/tree/master/src/main/kotlin")
        remoteLineSuffix.set("#L")
      }
    }
  }
}

fun Project.configurePublishing() {
  mavenPublishing {
    configure(
      KotlinJvm(
        javadocJar = JavadocJar.Dokka("dokkaGeneratePublicationHtml"),
        sourcesJar = SourcesJar.Sources(),
      ),
    )

    // The URL, license, developer, and SCM come from gradle.properties' POM_* keys, which every published project shares
    pom {
      name.set(project.name)
      description.set("Enables Prometheus to scrape metrics from endpoints behind a firewall via a proxy/agent pair connected over gRPC.")
    }

    publishToMavenCentral(automaticRelease = true)
    // Signed with the key make's publish targets export (signingInMemoryKey), and unsigned without it, as for a local
    // publish
    if (project.findProperty("signingInMemoryKey") != null) {
      signAllPublications()
    }
  }

  // A variant of the published Gradle module with no files resolves to nothing for a consumer that selects it, as the
  // Shadow plugin's did (see configureJars), so every publish, local or to Maven Central, fails on one.
  tasks.withType<GenerateModuleMetadata>().configureEach {
    val moduleFile = outputFile
    doLast {
      val module = groovy.json.JsonSlurper().parse(moduleFile.get().asFile) as Map<*, *>
      val empty =
        (module["variants"] as List<*>)
          .map { it as Map<*, *> }
          .filter { (it["files"] as List<*>?).isNullOrEmpty() }
          .map { it["name"] }
      check(empty.isEmpty()) { "The published Gradle module has variants with no files: $empty" }
    }
  }
}

fun Project.configureKotlinter() {
  tasks.withType<LintTask> {
    // This will exclude all files under build/generated/
    this.source = this.source.minus(fileTree(generatedSourcesDir)).asFileTree
  }
  tasks.withType<FormatTask> {
    this.source = this.source.minus(fileTree(generatedSourcesDir)).asFileTree
  }

  kotlinter {
    ignoreFormatFailures = false
    ignoreLintFailures = false
    reporters = arrayOf("checkstyle", "plain")
  }
}

fun Project.configureDetekt() {
  detekt {
    buildUponDefaultConfig = true
    allRules = false
    config.setFrom("$detektConfigDir/detekt.yml")
    baseline = file("$detektConfigDir/baseline.xml")
  }
}

fun Project.configureCoverage() {
  kover {
    // A second report variant over the same JVM test coverage, so the per-class rule below can have filters of its
    // own: Kover's verification rules cannot be filtered individually.
    currentProject {
      createVariant("perClass") {
        add("jvm")
      }
    }

    reports {
      filters {
        excludes {
          classes(
            // Generated gRPC stubs (proto-derived; no value in measuring)
            "$basePackage.grpc.*",
            // Generated by the buildconfig plugin
            "$basePackage.BuildConfig",
            // Generated by tscfg from config/config.conf
            "$basePackage.common.ConfigVals",
            "$basePackage.common.ConfigVals$*",
          )
        }
      }
      // Print a coverage summary to the console after `koverLog` runs.
      total {
        log {
          onCheck = true
          format = "<entity> line coverage: <value>%"
          coverageUnits = CoverageUnit.LINE
          aggregationForGroup = AggregationType.COVERED_PERCENTAGE
        }

        // Floors that catch a slide, not targets to chase. Codecov already gates a PR on dropping more
        // than a point from its base, but that only runs in CI and only on a PR; these fail the build
        // locally too, which is where a regression is cheapest to notice.
        //
        // Set below the measured values (line 97.4%, branch 90.4% as of this commit) so ordinary churn
        // does not break the build: deleting a well-covered file moves the total without anything getting
        // worse. Branch gets the wider margin because it is the noisier of the two -- one new `when` with
        // several arms shifts it further than a comparable number of new lines shifts line coverage.
        // Raise them when the real numbers have moved up and stayed there.
        verify {
          // Deliberately NOT onCheck. koverVerify has no way to tell "coverage genuinely regressed" from
          // "no tests ran", so wiring it into `check` fails at 0% for every legitimate test-less
          // invocation -- `./gradlew build -x test` in AGENTS.md and `make build`'s `clean build -x test` among
          // them. Each would need its own -x koverVerify, which is four places to forget. CI runs this
          // task explicitly alongside the suite (see ci.yml), and `make coverage-verify` runs it locally.
          onCheck = false
          rule("Line coverage floor") {
            minBound(MIN_LINE_COVERAGE_PCT, CoverageUnit.LINE, AggregationType.COVERED_PERCENTAGE)
          }
          rule("Branch coverage floor") {
            minBound(MIN_BRANCH_COVERAGE_PCT, CoverageUnit.BRANCH, AggregationType.COVERED_PERCENTAGE)
          }
        }
      }

      // Every handwritten class must clear MIN_CLASS_LINE_COVERAGE_PCT on its own, so a new untested class fails the
      // build instead of disappearing into the totals.
      variant("perClass") {
        filtersAppend {
          excludes {
            classes(
              // Compiler-generated classes (lambdas, coroutine bodies, SAM adapters) are named Outer$method$N, and
              // Kover counts each as a class: a one-line error-handler lambda at 0% would fail the floor while its
              // enclosing class is fully tested. Their lines still count toward the total floors above.
              "*$*$*",
              // JVM entry points (main, startSyncAgent) start a whole process, so tests use the embedded entry point
              // instead. The fat JARs' launchers only run in the forked JVMs of BaseOptionsTest and ExitOnFailureTest.
              $$"$$basePackage.Proxy$Companion",
              $$"$$basePackage.Agent$Companion",
              "$basePackage.agent.AgentLauncher",
              "$basePackage.proxy.ProxyLauncher",
            )
          }
        }
        verify {
          onCheck = false
          rule("Per-class line coverage floor") {
            groupBy = GroupingEntityType.CLASS
            minBound(MIN_CLASS_LINE_COVERAGE_PCT, CoverageUnit.LINE, AggregationType.COVERED_PERCENTAGE)
          }
        }
      }
    }
  }
}

fun Project.configureVersions() {
  // A pre-release qualifier is a `.` or `-` delimiter followed by a known unstable
  // keyword. `m\d` matches milestones (`-M1`/`.M2`) without catching stable classifiers
  // like `-macos`/`-MR1`, and the `[.-]` delimiter catches both dash-style (`-alpha`)
  // and dot-style (Netty's `.Beta1`) qualifiers while leaving `-jre`/`.Final` stable.
  val preReleaseQualifier =
    Regex("""[.-](rc|beta|alpha|m\d|cr|snapshot|eap|dev|milestone|pre)""", RegexOption.IGNORE_CASE)

  fun isNonStable(version: String): Boolean = preReleaseQualifier.containsMatchIn(version)

  // A full Git commit hash. grpc-kotlin published one to Maven Central as a version
  // (6f774052…), which the plugin ranks above every numbered release.
  val commitHash = Regex("""[0-9a-f]{40}""", RegexOption.IGNORE_CASE)

  // Held back on purpose, for the reasons `protoc` and `kotlinReflect` give in libs.versions.toml. Dependabot skips
  // their updates too (.github/dependabot.yml).
  val heldBack = setOf("com.google.protobuf:protoc", "org.jetbrains.kotlin:kotlin-reflect")

  tasks.withType<DependencyUpdatesTask>().configureEach {
    notCompatibleWithConfigurationCache("the dependency updates plugin is not compatible with the configuration cache")
    // Reject a commit-hash candidate always, and a pre-release candidate only when the
    // current version is stable. For dependencies we intentionally track on a pre-release
    // line (e.g. a detekt alpha), newer pre-releases are still surfaced as available updates.
    rejectVersionIf {
      ("${candidate.group}:${candidate.module}" in heldBack && candidate.version != currentVersion) ||
        commitHash.matches(candidate.version) ||
        (isNonStable(candidate.version) && !isNonStable(currentVersion))
    }

    // The starter's oldestSpringBootTest classpath holds what the oldest Spring Boot it supports sets, below the
    // catalog on purpose, and was listed as behind (micrometer-registry-prometheus 1.16.9 -> 1.18.0, with the catalog
    // at 1.18.0 already). Every other classpath resolves the catalog's versions.
    filterConfigurations = Spec { !it.name.startsWith("oldestSpringBoot") }

    // Prints only what is behind, and what could not be checked. The plugin's own report, which `make versions-all`
    // asks for with --output-formatter=plain, first lists every dependency already up to date.
    outputFormatter {
      val behind = outdated.dependencies.sortedBy { "${it.group}:${it.name}" }
      if (behind.isEmpty()) println("All dependencies are up to date")
      behind.forEach { d ->
        val latest = with(d.available) { release ?: milestone ?: integration }
        println(" - ${d.group}:${d.name} ${d.version} -> $latest")
      }
      unresolved.dependencies.sortedBy { "${it.group}:${it.name}" }.forEach {
        println(" ? ${it.group}:${it.name}:${it.version} could not be checked")
      }
      if (gradle.current.isUpdateAvailable) {
        println(" - Gradle ${gradle.running.version} -> ${gradle.current.version}")
      }
    }
  }
}
