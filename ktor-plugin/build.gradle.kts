import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import com.vanniktech.maven.publish.SourcesJar

// The Ktor plugin: installed in a Ktor app, it runs an embedded agent with the app and serves the app's metrics registry
// in-process. Published alongside the agent, at the agent's version. The root project applies these plugins, with their
// versions, so they're applied here by id.
plugins {
  id("org.jetbrains.kotlin.jvm")
  id("com.vanniktech.maven.publish")
  id("org.jetbrains.dokka")
  id("org.jetbrains.kotlinx.kover")
  id("dev.detekt")
  id("org.jmailen.kotlinter")
}

// As the root project takes it, for a snapshot or the consumer check's throwaway version
providers.gradleProperty("overrideVersion").orNull?.let { version = it }

val pluginArtifactId = "prometheus-proxy-ktor"

base.archivesName = pluginArtifactId

kotlin {
  jvmToolchain(libs.versions.jvm.get().toInt())
}

dependencies {
  // In the POM, at compile scope, since the plugin's API names their types: the agent, at this version (its
  // EmbeddedAgentConfig.Builder and EmbeddedAgentInfo, and the PrometheusRegistry the plugin takes, which the agent's
  // own API brings); and Ktor's server core (Application, ApplicationPlugin).
  api(project(":"))
  api(libs.ktor.server.core)
  // The agent brings Ktor's BOM for what a Gradle app runs with, which raises each of its Ktor modules to the agent's
  // version. Here it's for what the app compiles against too, as ktor-server-core, above, is raised there.
  api(platform(libs.ktor.bom))
  implementation(libs.kotlin.logging)

  testImplementation(libs.kotest)
  testImplementation(libs.mockk)
  testImplementation(libs.ktor.server.test.host)
  // An app on a real engine, which ServerBindFailureTest runs in a JVM of its own
  testImplementation(libs.ktor.server.cio)
  testImplementation(libs.ktor.server.config.yaml)
  testImplementation(libs.ktor.server.metrics.micrometer)
  testImplementation(libs.micrometer.registry.prometheus)
  testImplementation(libs.prometheus.metrics.core)
  testImplementation(libs.logback.classic)
}

tasks.test {
  useJUnitPlatform()
  // `./gradlew test --tests "io.prometheus.containers.*"`, as make container-tests, lincheck-tests, and the like run,
  // filters this task too; a filter that names none of its specs runs none, rather than failing the build
  filter.isFailOnNoMatchingTests = false
  // On the runtime the root project's tests and the Docker images use, as the main code compiles for Java 17
  javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(libs.versions.testJvm.get()) }
  // The docs site's Ktor Plugin page, whose settings table KtorPluginPageTest checks, so an edit to it reruns the specs
  inputs
    .file("../website/prometheus-proxy/docs/ktor-plugin.md")
    .withPropertyName("settingsPage")
    .withPathSensitivity(PathSensitivity.RELATIVE)
}

detekt {
  buildUponDefaultConfig = true
  allRules = false
  config.setFrom(rootProject.file("config/detekt/detekt.yml"))
}

kotlinter {
  ignoreFormatFailures = false
  ignoreLintFailures = false
  reporters = arrayOf("checkstyle", "plain")
}

// The root project aggregates this project's coverage (kover(project(":ktor-plugin"))), so its floors cover the plugin
// too; its per-class rule reads a variant of the same name here.
kover {
  currentProject {
    createVariant("perClass") {
      add("jvm")
    }
  }
}

dokka {
  moduleName.set(pluginArtifactId)
  dokkaSourceSets.main {
    sourceLink {
      localDirectory.set(file("src/main/kotlin"))
      remoteUrl("https://github.com/pambrose/prometheus-proxy/tree/master/ktor-plugin/src/main/kotlin")
      remoteLineSuffix.set("#L")
    }
  }
}

mavenPublishing {
  configure(
    KotlinJvm(
      javadocJar = JavadocJar.Dokka("dokkaGeneratePublicationHtml"),
      sourcesJar = SourcesJar.Sources(),
    ),
  )
  coordinates(artifactId = pluginArtifactId)

  pom {
    name.set(pluginArtifactId)
    description.set("A Ktor plugin that runs a prometheus-proxy agent with the app and serves its metrics in-process.")
    // The URL, license, developer, and SCM come from the root's gradle.properties, as the root project's do
  }

  publishToMavenCentral(automaticRelease = true)
  // As the root project does: unsigned when no GPG key is given, as for a local publish
  if (project.findProperty("signingInMemoryKey") != null) {
    signAllPublications()
  }
}
