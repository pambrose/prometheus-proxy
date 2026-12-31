// A Gradle app on an older Ktor that adds Ktor's Micrometer plugin, as the docs site's Ktor Plugin page shows, and the
// agent, by itself or with the Ktor plugin. Either brings Ktor's BOM, which raises every Ktor module the app has to the
// agent's version, not only those the agent uses: with Micrometer's left at 3.3, each routed request got a 500. check.sh
// runs `ktorVersions` with each, which fails on a module at another version, against what `make consumer-check`
// published to the local Maven repository.
plugins {
  java
}

repositories {
  mavenCentral()
  mavenLocal { content { includeGroup("com.pambrose") } }
}

val agentArtifact: String by project
val proxyVersion: String by project
val ktorVersion: String by project

dependencies {
  implementation("com.pambrose:$agentArtifact:$proxyVersion")
  implementation("io.ktor:ktor-server-metrics-micrometer:3.3.5")
}

tasks.register("ktorVersions") {
  doLast {
    val modules =
      configurations.runtimeClasspath.get().incoming.resolutionResult.allComponents
        .mapNotNull { it.moduleVersion }
        .filter { it.group == "io.ktor" }
    check(modules.any { it.name.startsWith("ktor-server-metrics-micrometer") }) { "Micrometer's Ktor plugin is missing" }
    val others = modules.filter { it.version != ktorVersion }
    check(others.isEmpty()) { "Ktor isn't at $ktorVersion in every module: $others" }
  }
}
