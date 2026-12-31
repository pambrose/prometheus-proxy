@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.maps.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.common.dashboard.shouldPrecede
import io.prometheus.containers.support.ContainerTestSupport
import io.prometheus.misc.MakeRecipes.recipe
import org.testcontainers.utility.DockerImageName
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

// What CI runs should change only with a diff in the repo, and a hung job should give its check back (October #38).
class CiHygieneTest : StringSpec() {
  // Each workflow's parsed YAML, by file name.
  private val workflows by lazy {
    File(WORKFLOWS_DIR)
      .listFiles { file -> file.extension == "yml" }
      .orEmpty()
      .sortedBy { it.name }
      .associate { it.name to Yaml.default.parseToYamlNode(it.readText()) as YamlMap }
  }

  // Each workflow's jobs, keyed by workflow-file/job-name.
  private val jobs by lazy {
    workflows.flatMap { (file, root) ->
      val jobs = requireNotNull(root.get<YamlMap>("jobs")) { "no jobs in $file" }
      jobs.entries.map { (name, job) -> "$file/${name.content}" to job as YamlMap }
    }
  }

  // The Makefile's assignments, by name.
  private val makeVars by lazy {
    MAKE_ASSIGNMENT.findAll(File(MAKEFILE).readText()).associate { it.groupValues[1] to it.groupValues[2] }
  }

  // The jobs make release-check requires to have run and passed for the release commit, as workflow-file/job-name:
  // RELEASE_REQUIRED_JOBS, with the lines it continues onto, split as release-check splits it.
  private val requiredJobs by lazy {
    requireNotNull(REQUIRED_JOBS.find(File(MAKEFILE).readText())) { "no RELEASE_REQUIRED_JOBS in the Makefile" }
      .groupValues[1]
      .replace(CONTINUATION, " ")
      .split(';')
      .map { it.trim() }
  }

  // Each run of a workflow job as release-check reads it from the Actions API, workflow-file/name: the job's name, or
  // its key without one, a run per value of each matrix variable the name holds.
  private val jobRuns by lazy {
    workflows.flatMap { (file, root) ->
      root.get<YamlMap>("jobs")?.entries.orEmpty().flatMap { (key, node) ->
        val job = node as YamlMap
        val name = job.get<YamlScalar>("name")?.content ?: key.content
        val matrix = job.get<YamlMap>("strategy")?.get<YamlMap>("matrix")
        MATRIX_VARIABLE
          .findAll(name)
          .fold([name]) { names, variable ->
            val values = matrix?.get<YamlList>(variable.groupValues[1])?.items.orEmpty().map { it.scalar() }
            names.flatMap { run -> values.map { run.replace(variable.value, it) } }
          }.map { "$file/$it" }
      }
    }
  }

  // Every demo's compose file, one per directory under demos/ that has one.
  private val demoComposeFiles by lazy {
    File(DEMOS_DIR)
      .listFiles { file -> file.isDirectory }
      .orEmpty()
      .map { File(it, DEMO_COMPOSE) }
      .filter { it.isFile }
      .sortedBy { it.invariantSeparatorsPath }
  }

  // The Kubernetes demo's manifests and kind cluster configs, which name its third-party images: it runs on kind, not
  // compose.
  private val kubernetesDemoFiles by lazy {
    KUBERNETES_DEMO_IMAGE_DIRS
      .flatMap { dir -> File(dir).listFiles { file -> file.extension in YAML_EXTENSIONS }.orEmpty().toList() }
      .sortedBy { it.invariantSeparatorsPath }
  }

  // The images a compose file, Kubernetes manifest, or kind config pulls: the value of every `image:` key, but the
  // :local ones demo.sh tags, the proxy, agent, and app images it builds or pulls.
  private fun pulledImages(file: File) =
    YAML_IMAGE
      .findAll(file.readText())
      .map { it.groupValues[1] }
      .filterNot { it.endsWith(":local") }
      .toList()

  init {
    // Without one, a hung harness test would hold the required build check for GitHub's 6-hour default. A job that
    // calls a reusable workflow can't set it; that workflow's own jobs do.
    "every workflow job should set timeout-minutes" {
      workflows.shouldNotBeEmpty()

      jobs
        .filter { (_, job) -> !job.has("timeout-minutes") && !job.has("uses") }
        .map { (name, _) -> name }
        .shouldBeEmpty()
    }

    // A tag can be pushed again for another image, and a digest can't. The tag stays alongside it for the reader.
    "every tool image in the Makefile should be pinned by digest" {
      val images = makeVars.filterKeys { it.endsWith("_IMAGE") }
      images.keys shouldContainAll ["PROMETHEUS_IMAGE", "HELM_IMAGE", "KUBECONFORM_IMAGE", "ZIZMOR_IMAGE"]

      images.forEach { (name, image) -> withClue(name) { image shouldMatch DIGEST_PINNED } }
    }

    // The digest check reads the assignments it finds, so one it can't read, as an *_IMAGE ?= would have been, escapes
    // it (December 16 tests review, #72).
    "the Makefile's assignments should be read whatever operator makes them" {
      makeVars.keys shouldContainAll ["PROMETHEUS_IMAGE", "RELEASE_BRANCH", "IMAGE_LABELS"]
      val operators = ["=", ":=", "::=", "?=", "+=", "!="]
      operators.map { "A_IMAGE $it x" }.filterNot { MAKE_ASSIGNMENT.matches(it) }.shouldBeEmpty()
    }

    // make zizmor runs the audit the zizmor workflow runs, so a finding one reports, the other does too: the two pin
    // the same zizmor, which AGENTS.md says to update together.
    "make zizmor and the zizmor workflow should run the same zizmor" {
      val version = ZIZMOR_TAG.find(makeVars["ZIZMOR_IMAGE"].orEmpty())?.groupValues?.get(1)
      version shouldNotBe null
      val runs = stepsUsing(ZIZMOR_ACTION)
      runs.shouldNotBeEmpty()

      runs.map { (_, step) -> step.input("version") }.distinct() shouldBe [version]
    }

    // The nginx demo's agent-legacy is release 4.6.0's agent on purpose, from before the stream keepalives the demo
    // shows, so Dependabot, which would move it to the latest release, leaves its image alone.
    "the nginx demo's legacy agent should stay release 4.6.0's, which Dependabot leaves alone" {
      LEGACY_AGENT_IMAGE.find(File(NGINX_DEMO_COMPOSE).readText())?.groupValues?.get(1).orEmpty() shouldMatch
        Regex("""pambrose/prometheus-agent:4\.6\.0@sha256:[0-9a-f]{64}""")

      val nginx = dependabotUpdates().single { it.get<YamlScalar>("directory")?.content == "/$NGINX_DEMO_DIR" }
      nginx
        .get<YamlList>("ignore")
        ?.items
        .orEmpty()
        .map { (it as YamlMap).get<YamlScalar>("dependency-name")?.content } shouldContain "pambrose/prometheus-agent"
    }

    // container-tests is a required check, and an nginx tag moves with every nginx and Alpine rebuild (November #37).
    // The suite's own proxy and agent images (the *_TEST_IMAGE ones) are built from this checkout, so have no digest.
    // Testcontainers inspects and runs an image by the whole name it's given, and pulls the digest.
    "every third-party image the container suite runs should be pinned by digest" {
      val images =
        CONTAINER_IMAGE
          .findAll(File(CONTAINER_TEST_SUPPORT).readText())
          .associate { it.groupValues[1] to it.groupValues[2] }
          .filterKeys { !it.endsWith("_TEST_IMAGE") }
      images.keys shouldContainAll ["NGINX_IMAGE", "PROMETHEUS_IMAGE"]

      images.forEach { (name, image) ->
        withClue(name) {
          image shouldMatch DIGEST_PINNED
          val parsed = DockerImageName.parse(image)
          parsed.versionPart shouldBe image.substringAfter("@")
          parsed.asCanonicalNameString() shouldBe image
        }
      }
    }

    // check-rules' promtool and the Prometheus the container suite scrapes through are meant to be one release.
    "the container suite should run the Prometheus image the Makefile pins" {
      ContainerTestSupport.PROMETHEUS_IMAGE shouldBe makeVars["PROMETHEUS_IMAGE"]
    }

    // Each demo's compose file (demos/<name>/docker/compose.yml) pulls its third-party images, and check-rules
    // validates each demo's Prometheus config with the Makefile's promtool, so a demo runs that Prometheus. Their
    // proxy and agent images are tagged :local, whether demo.sh pulled them from Docker Hub at the latest release or
    // built them from this checkout, so have no digest.
    "every image a demo pulls should be pinned by digest, its Prometheus the Makefile's" {
      val composeFiles = demoComposeFiles.map { it.invariantSeparatorsPath }
      composeFiles shouldContainAll [BASICS_DEMO_COMPOSE, NETWORK_DEMO_COMPOSE]

      demoComposeFiles.forEach { file ->
        withClue(file.invariantSeparatorsPath) {
          val images = pulledImages(file)
          images.shouldNotBeEmpty()
          images.forEach { image -> withClue(image) { image shouldMatch DIGEST_PINNED } }
          images.filter { it.startsWith("prom/prometheus:") }.forEach { it shouldBe makeVars["PROMETHEUS_IMAGE"] }
        }
      }

      // The basics demo runs both, so the walk above has a Prometheus and a Grafana to check.
      pulledImages(File(BASICS_DEMO_COMPOSE)).map { it.substringBefore(":") } shouldContainAll
        ["prom/prometheus", "grafana/grafana"]
    }

    // The Kubernetes demo (demos/kubernetes) has no compose file: its kind clusters' node image is in its kind configs,
    // and Prometheus and the Python image its services and targets-sync run on are in its manifests. check-rules
    // validates its Prometheus config with the Makefile's promtool, so it runs that Prometheus too. Its proxy and agent
    // images are the charts' own at the latest release, or ones built from this checkout and loaded into the clusters,
    // which demo.sh names on helm's command line, not here.
    "every image the Kubernetes demo runs should be pinned by digest, its Prometheus the Makefile's" {
      val images = kubernetesDemoFiles.flatMap(::pulledImages)
      images.map { it.substringBefore(":") }.distinct() shouldContainAll
        ["kindest/node", "prom/prometheus", "python"]

      images.forEach { image -> withClue(image) { image shouldMatch DIGEST_PINNED } }
      images.filter { it.startsWith("prom/prometheus:") }.forEach { it shouldBe makeVars["PROMETHEUS_IMAGE"] }
    }

    // A Dockerfile builds on its base images by tag unless it names their digests: the proxy's and the agent's, the
    // demo apps', and the nginx example's, whose tag moves with every nginx and Alpine rebuild. A FROM of an earlier
    // stage, of an ARG, or of scratch names no image.
    "every base image a Dockerfile builds on should be pinned by digest" {
      val dockerfiles =
        DOCKERFILE_DIRS
          .flatMap { dir ->
            File(dir)
              .walkTopDown()
              .onEnter { it.name !in BUILD_OUTPUT_DIRS }
              .filter { it.isFile && (it.name == DOCKERFILE || it.name.endsWith(".$DOCKERFILE")) }
              .toList()
          }.sortedBy { it.invariantSeparatorsPath }
      dockerfiles.map { it.invariantSeparatorsPath } shouldContainAll [PROXY_DOCKERFILE, NGINX_EXAMPLE_DOCKERFILE]

      dockerfiles.forEach { file ->
        withClue(file.invariantSeparatorsPath) {
          val froms = FROM_LINE.findAll(file.readText()).map { it.groupValues[1] to it.groupValues[2] }.toList()
          val stages = froms.map { (_, stage) -> stage }.filter { it.isNotEmpty() }.toSet()
          val images = froms.map { (image, _) -> image }.filterNot { it == SCRATCH || it.startsWith("$") }
          val pulled = images.filterNot { it in stages }
          pulled.shouldNotBeEmpty()
          pulled.forEach { image -> withClue(image) { image shouldMatch DIGEST_PINNED } }
        }
      }
    }

    // Without a version, setup-uv installs the newest uv, so what builds and deploys the docs site changed with each uv
    // release and no diff here (November #25). And docs-site checks the build docs.yml deploys only if both install the
    // same one.
    "every setup-uv step should pin uv's version, and all of them the same one" {
      val setupUv = stepsUsing(SETUP_UV)
      setupUv.shouldNotBeEmpty()

      setupUv
        .filter { (_, step) -> step.input("version") == null && step.input("version-file") == null }
        .map { (name, _) -> name }
        .shouldBeEmpty()
      setupUv.map { (_, step) -> step.input("version") ?: step.input("version-file") }.distinct() shouldHaveSize 1
    }

    // setup-gradle saves its cache only on the default branch unless told otherwise, and master moves only at a
    // release, so pull requests to develop restored a cache as old as the last release and downloaded the rest from
    // Maven Central, whose rate limit failed jobs. Develop's pushes save it too, and no pull request's run does, so a
    // branch's build leaves nothing in a cache another run restores.
    "every setup-gradle step should save its cache on develop and master alone" {
      val setupGradle = stepsUsing(SETUP_GRADLE)
      setupGradle.shouldNotBeEmpty()

      setupGradle
        .filter { (_, step) -> step.input("cache-read-only") != SAVE_ON_RUN_BRANCHES }
        .map { (name, _) -> name }
        .shouldBeEmpty()
    }

    // A job renamed, or a matrix value changed, without RELEASE_REQUIRED_JOBS following it would stop the next release
    // at release-check, which finds no such job for the commit.
    "every job RELEASE_REQUIRED_JOBS lists should be one a workflow runs, under the name release-check reads" {
      jobRuns shouldContainAll ["$DOCS_WORKFLOW/build", "security.yml/image-scan (proxy)"]
      requiredJobs.shouldNotBeEmpty()
      requiredJobs.filterNot { it in jobRuns }.shouldBeEmpty()
    }

    // The live site describes the release its visitors can install, so only make release deploys it, through the
    // workflow_dispatch make gh-docs starts once the release is published. A push to master builds the site and the
    // KDocs, a check make release-check requires, without uploading or deploying them. Its check of every check run
    // passes a commit this job never ran for, so the job is in RELEASE_REQUIRED_JOBS too, as the build the deploy
    // repeats.
    "the docs site should deploy only from the workflow_dispatch make release starts" {
      workflows
        .getValue(DOCS_WORKFLOW)
        .get<YamlMap>("on")
        ?.entries
        ?.keys
        ?.map { it.content }
        .orEmpty() shouldContainAll ["push", "workflow_dispatch"]

      val docsJobs = jobs.toMap()
      docsJobs.getValue("$DOCS_WORKFLOW/deploy").get<YamlScalar>("if")?.content shouldBe DISPATCH_ONLY
      val uploads =
        docsJobs
          .getValue("$DOCS_WORKFLOW/build")
          .get<YamlList>("steps")
          ?.items
          .orEmpty()
          .map { it as YamlMap }
          .filter { it.get<YamlScalar>("uses")?.content.orEmpty().startsWith(UPLOAD_PAGES) }
      uploads shouldHaveSize 1
      uploads.single().get<YamlScalar>("if")?.content shouldBe DISPATCH_ONLY

      val makefile = File(MAKEFILE).readText()
      makefile shouldContain Regex("""(?m)^gh-docs:.*\n\tgh workflow run $DOCS_WORKFLOW$""")
      makefile shouldContain "$(MAKE) --no-print-directory gh-docs"
      requiredJobs shouldContain "$DOCS_WORKFLOW/build"
    }

    // Pull requests go to develop, and make release fast-forwards master, the default branch, to each release
    // (AGENTS.md's Branches), so a workflow a push or pull request runs has to run on both: one that left out develop
    // would check no pull request, nor the commit release-check reads.
    "every workflow a push or pull request runs should run on develop and master" {
      val triggers =
        workflows.flatMap { (file, root) ->
          val on = root.get<YamlMap>("on")
          [PUSH, PULL_REQUEST].mapNotNull { event -> on?.get<YamlNode>(event)?.let { "$file/$event" to it } }
        }
      triggers.map { (name, _) -> name } shouldContainAll ["ci.yml/$PUSH", "$BASE_BRANCH_WORKFLOW/$PULL_REQUEST"]

      triggers
        .filterNot { (_, trigger) -> (trigger as? YamlMap)?.branches() == RUN_BRANCHES }
        .map { (name, _) -> name }
        .shouldBeEmpty()
    }

    // The slow jobs' checks run locally before each commit (AGENTS.md's Before Each Commit), so the repository owner's
    // own pull requests into develop skip them, and the push to develop runs them once merged. A release requires each,
    // so a merge that broke one can't be published. The branch protection takes a skipped job for a passed one, but a
    // skipped matrix job reports under its unexpanded name, which would leave its required checks waiting forever.
    "only the slow jobs should skip the owner's own pull requests, and a release and make pre-merge should run each" {
      val skipping = jobs.filter { (_, job) -> job.get<YamlScalar>("if")?.content == SKIPS_OWNERS_PULL_REQUESTS }

      skipping.map { (name, _) -> name } shouldContainExactlyInAnyOrder
        [
          "ci.yml/build",
          "ci.yml/tla",
          "ci.yml/go",
          "ci.yml/rust",
          "ci.yml/consumer-check",
          "container-tests.yml/container-tests",
          "container-tests.yml/helm-smoke",
        ]
      skipping.filter { (_, job) -> job.has("strategy") }.map { (name, _) -> name }.shouldBeEmpty()
      requiredJobs shouldContainAll skipping.map { (name, _) -> name }

      // make pre-merge runs ci.yml's jobs as make ci does (CI_JOBS), and container-tests.yml's by their names.
      val preMerge = makeVars["PRE_MERGE_JOBS"].orEmpty().split(' ')
      preMerge shouldContain "$(CI_JOBS)"
      preMerge shouldContainAll
        skipping.map { (name, _) -> name }.filterNot { it.startsWith("ci.yml/") }.map { it.substringAfter('/') }
    }

    // The scan leaves out the same pull requests, but by its steps' conditions: it's a matrix job, so one of its own
    // would skip it under its unexpanded name. A step without one would run on those pull requests, and fail with no
    // checkout or image.
    "the image scan should do nothing on the owner's own pull requests, but still report each of its checks" {
      val scan = jobs.toMap().getValue(IMAGE_SCAN_JOB)
      scan.has("strategy") shouldBe true
      scan.has("if") shouldBe false
      scan.get<YamlMap>("env")?.get<YamlScalar>("SCAN")?.content shouldBe "\${{ $SKIPS_OWNERS_PULL_REQUESTS }}"

      val conditions =
        scan.get<YamlList>("steps")?.items.orEmpty().map { (it as YamlMap).get<YamlScalar>("if")?.content.orEmpty() }
      conditions.shouldNotBeEmpty()
      // The rest wait for the image, whose step has the condition
      conditions.filterNot { it == IF_SCANNING || it.startsWith("always() && $IF_IMAGE_BUILT") }.shouldBeEmpty()
    }

    // GitHub cancels a run that waits in its concurrency group when a newer one joins, whatever cancel-in-progress
    // says, so with one group for develop, the second of three quick merges lost its run, and its TLA+ change the full
    // check, which the next run's own commit didn't call for (December 27 #27). Only the site's deploys share one,
    // since two must not run at once, and the newest is the one to keep.
    "no run of a push should share its concurrency group with another" {
      val pushed = workflows.filterValues { it.get<YamlMap>("on")?.has(PUSH) == true }
      pushed.keys shouldContainAll ["ci.yml", "container-tests.yml", "security.yml", "zizmor.yml", DOCS_WORKFLOW]

      pushed.forEach { (file, root) ->
        withClue(file) {
          root.get<YamlMap>("concurrency")?.get<YamlScalar>("group")?.content shouldBe
            if (file == DOCS_WORKFLOW) DEPLOYS_QUEUE else NEWEST_OF_PULL_REQUEST
        }
      }
    }

    // A run holds its jobs' checks, and the branch protection takes a skipped one for passed, so the cleanup's deletion
    // of a skipped run, as container-tests.yml's is on the repository owner's own pull request, left the pull request
    // waiting for them (December 27 #15). The step's script runs here as the workflow runs it, against a gh that lists
    // these runs.
    "the cleanup should delete only the finished runs past the log retention" {
      val job = jobs.toMap().getValue("cache-cleanup.yml/cleanup")
      val retention = job.get<YamlMap>("env")?.get<YamlScalar>("LOG_RETENTION_DAYS")?.content.orEmpty()
      val script =
        job
          .get<YamlList>("steps")
          ?.items
          .orEmpty()
          .map { (it as YamlMap).get<YamlScalar>("run")?.content.orEmpty() }
          .single { "actions/runs" in it }

      val expired = Instant.now().minus(Duration.ofDays(retention.toLong() + 1))
      val recent = Instant.now().minus(Duration.ofDays(1))
      val runs =
        [
          WorkflowRun(1, expired, "completed", "success"),
          WorkflowRun(2, expired, "completed", "skipped"),
          WorkflowRun(3, expired, "in_progress", null),
          WorkflowRun(4, recent, "completed", "success"),
          WorkflowRun(5, recent, "completed", "skipped"),
          WorkflowRun(6, recent, "completed", "cancelled"),
        ]
      deletedRuns(script, retention, runs) shouldBe [1L, 2L]
    }

    // A Gradle dependency Dependabot ignores outright gets no update, a security fix's included, unless someone tracks
    // it by hand, as netty-tcnative's were (December 4 audit, #29). Each Gradle ignore names the update types or
    // versions it skips, so the others still come.
    "Dependabot should ignore no Gradle dependency outright" {
      val gradle =
        dependabotUpdates().single { it.get<YamlScalar>("package-ecosystem")?.content == GRADLE_ECOSYSTEM }
      val ignores = gradle.get<YamlList>("ignore")?.items.orEmpty().map { it as YamlMap }
      ignores.shouldNotBeEmpty()
      ignores
        .filterNot { it.has("update-types") || it.has("versions") }
        .map { it.get<YamlScalar>("dependency-name")?.content }
        .shouldBeEmpty()
    }

    // The catalog holds protoc and kotlin-reflect behind on purpose, since an app's older protobuf-java or
    // kotlin-stdlib can't run a newer one's code, so no routine bump may raise either: Dependabot skips each version
    // update, but not a security update, and make versions lists neither.
    "protoc and kotlin-reflect should be held back, in the catalog, Dependabot, and make versions" {
      val catalog = File("gradle/libs.versions.toml").readText()

      fun version(name: String) =
        requireNotNull(Regex("""(?m)^$name = "([\d.]+)"$""").find(catalog)) { "no $name in the catalog" }
          .groupValues[1]
          .split('.')
          .map { it.toInt() }

      fun List<Int>.isBefore(other: List<Int>) =
        zip(other).firstOrNull { (a, b) -> a != b }?.let { (a, b) -> a < b } ?: (size < other.size)

      version("protoc").isBefore(version("protobufJava")).shouldBeTrue()
      version("kotlinReflect").isBefore(version("kotlin")).shouldBeTrue()

      val held = ["com.google.protobuf:protoc", "org.jetbrains.kotlin:kotlin-reflect"]
      val ignores =
        dependabotUpdates()
          .single { it.get<YamlScalar>("package-ecosystem")?.content == GRADLE_ECOSYSTEM }
          .get<YamlList>("ignore")
          ?.items
          .orEmpty()
          .map { it as YamlMap }
          .associate { ignore ->
            ignore.get<YamlScalar>("dependency-name")?.content to
              ignore.get<YamlList>("update-types")?.items.orEmpty().map { it.scalar() }
          }
      held.forEach { dependency ->
        ignores[dependency].orEmpty() shouldContainExactlyInAnyOrder
          ["major", "minor", "patch"].map { "version-update:semver-$it" }
      }

      File("build.gradle.kts").readText() shouldContain
        "val heldBack = setOf(${held.joinToString { "\"$it\"" }})"
    }

    // The wrapper checks the distribution it downloads against the checksum it pins, so a swapped distribution fails
    // rather than runs. make upgrade-wrapper writes it from Gradle's site, at both of its runs (December 4 audit, #9).
    "the Gradle wrapper should pin its distribution's SHA-256" {
      File(WRAPPER_PROPERTIES).readText() shouldContain Regex("""(?m)^distributionSha256Sum=[0-9a-f]{64}$""")
      val upgrades =
        recipe(File(MAKEFILE).readText(), "upgrade-wrapper").lines().filter { "wrapper --gradle-version" in it }
      upgrades.shouldNotBeEmpty()
      upgrades.filterNot { "--gradle-distribution-sha256-sum=" in it }.shouldBeEmpty()
    }

    // Dependabot's version updates go where pull requests go. Its security updates ignore target-branch and always open
    // against master, where the Base Branch check fails them until they're retargeted.
    "every Dependabot update should go to develop" {
      val updates = dependabotUpdates()
      updates.shouldNotBeEmpty()

      updates
        .filterNot { it.get<YamlScalar>("target-branch")?.content == DEVELOP }
        .map { it.get<YamlScalar>("package-ecosystem")?.content }
        .shouldBeEmpty()
    }

    // make release cuts a release on develop and moves master to it only by a fast-forward: release-check fails a
    // release master couldn't fast-forward to, and release-promote's push is never forced, so it can't drop a hotfix.
    // It runs once the GitHub release has the JARs master's README links to, and before gh-docs deploys from master.
    "a release should be cut from develop and fast-forward master to it" {
      val makefile = File(MAKEFILE).readText()
      makefile shouldContain Regex("""(?m)^RELEASE_BRANCH \?= $DEVELOP$""")
      makeVars["RELEASED_BRANCH"] shouldBe MASTER
      recipe(makefile, "release-check") shouldContain "git merge-base --is-ancestor origin/$(RELEASED_BRANCH) HEAD"

      val release = recipe(makefile, "release")
      release.shouldPrecede("$(MAKE) github-release", "$(MAKE) release-promote", "$(MAKE) --no-print-directory gh-docs")

      val promote = recipe(makefile, "release-promote")
      promote shouldContain "git push --quiet origin \"HEAD:refs/heads/$(RELEASED_BRANCH)\""
      promote shouldNotContain FORCED_PUSH
    }

    // GitHub offers master as a new pull request's base, so the Base Branch check, which master's branch protection
    // requires, fails one into master unless it comes from a hotfix/ branch. Its script runs here as the workflow runs
    // it, with the event's branch names in its environment. It runs for a pull request into develop too, and for an
    // edit, so retargeting one to develop replaces its failed run with a passing one.
    "the Base Branch check should let only a hotfix branch's pull request into master" {
      val workflow = workflows.getValue(BASE_BRANCH_WORKFLOW)
      workflow
        .get<YamlMap>("on")
        ?.get<YamlMap>(PULL_REQUEST)
        ?.get<YamlList>("types")
        ?.items
        .orEmpty()
        .map { it.scalar() } shouldContain "edited"

      val script =
        requireNotNull(
          jobs
            .toMap()
            .getValue("$BASE_BRANCH_WORKFLOW/base-branch")
            .get<YamlList>("steps")
            ?.items
            ?.single()
            ?.let { (it as YamlMap).get<YamlScalar>("run")?.content },
        ) { "the base-branch job has no script" }

      // Each case is a pull request's base, its branch, and whether the check passes it.
      val cases =
        [
          Triple(DEVELOP, "show-cert-expiry", true),
          Triple(DEVELOP, MASTER, true),
          Triple(MASTER, "hotfix/cert-expiry", true),
          Triple(MASTER, "show-cert-expiry", false),
          Triple(MASTER, DEVELOP, false),
          Triple(MASTER, "dependabot/gradle/gradle-minor-and-patch", false),
          Triple(MASTER, "hotfix", false),
        ]
      cases.filterNot { (base, head, passed) -> passes(script, base, head) == passed }.shouldBeEmpty()
    }

    // The catalogs' main branches move, and with them the schemas that helm-lint validates against.
    "the Kubernetes and CRD schemas should come from a fixed commit of their catalogs" {
      ["KUBERNETES_SCHEMAS_COMMIT", "CRD_SCHEMAS_COMMIT"].forEach { commit ->
        withClue(commit) { makeVars[commit].orEmpty() shouldMatch Regex("[0-9a-f]{40}") }
      }
      makeVars["KUBERNETES_SCHEMA"].orEmpty() shouldContain "/kubernetes-json-schema/$(KUBERNETES_SCHEMAS_COMMIT)/"
      makeVars["CRD_SCHEMA"].orEmpty() shouldContain "/CRDs-catalog/$(CRD_SCHEMAS_COMMIT)/"
    }

    // GitHub refuses some of the runners' downloads of the schemas, which failed the job, so a run keeps them for the
    // next. With two locations, kubeconform asked the first for the ServiceMonitor's too, and doesn't keep a 404.
    "the helm job should keep the schemas helm-lint downloads, each from one location" {
      val cache = stepsUsing(CACHE).filter { (job, _) -> job == "ci.yml/helm" }.map { (_, step) -> step }.single()
      cache.input("path") shouldBe makeVars["KUBECONFORM_CACHE"]
      // A chart that needs another schema, or a catalog's new commit, saves a new cache, which starts from the last.
      cache.input("key").orEmpty() shouldContain "hashFiles('Makefile', 'charts/**')"
      cache.input("key").orEmpty().substringBefore("$") shouldBe cache.input("restore-keys")

      val lint = recipe(File(MAKEFILE).readText(), "helm-lint")
      lint shouldContain "$(KUBECONFORM_CACHE):/cache"
      lint shouldContain "-cache /cache"
      Regex("-schema-location").findAll(lint).count() shouldBe 1
    }
  }

  // Every step that runs an action, as workflow-file/job-name to the step, given the action's name up to its @.
  private fun stepsUsing(action: String) =
    jobs.flatMap { (name, job) ->
      job
        .get<YamlList>("steps")
        ?.items
        .orEmpty()
        .filter { step -> (step as YamlMap).get<YamlScalar>("uses")?.content.orEmpty().startsWith(action) }
        .map { step -> name to step }
    }

  // Dependabot's update entries.
  private fun dependabotUpdates() =
    (Yaml.default.parseToYamlNode(File(DEPENDABOT).readText()) as YamlMap)
      .get<YamlList>("updates")
      ?.items
      .orEmpty()
      .map { it as YamlMap }

  // The branches a push or pull_request trigger names, or null for one that names none.
  private fun YamlMap.branches() = get<YamlList>("branches")?.items?.map { it.scalar() }?.toSet()

  // Whether the Base Branch job's script passes a pull request from head into base.
  private fun passes(
    script: String,
    base: String,
    head: String,
  ) = runScript(script, ["BASE_REF" to base, "HEAD_REF" to head]).first == 0

  // The runs the cleanup's script deletes, of those a stub gh lists.
  private fun deletedRuns(
    script: String,
    retention: String,
    runs: List<WorkflowRun>,
  ): List<Long> {
    val stub = createTempDirectory("actions-cleanup").toFile()
    try {
      File(stub, "gh").apply {
        writeText(GH_STUB)
        setExecutable(true) shouldBe true
      }
      File(stub, "runs.json").writeText(runs.joinToString(",", """{"workflow_runs": [""", "]}") { it.json() })
      val environment =
        [
          "PATH" to "${stub.path}${File.pathSeparator}${System.getenv("PATH")}",
          "STUB_DIR" to stub.path,
          "GH_REPO" to "owner/repo",
          "LOG_RETENTION_DAYS" to retention,
        ]
      val (exitCode, output) = runScript(script, environment)
      withClue(output) { exitCode shouldBe 0 }
      return File(stub, "deleted").takeIf { it.exists() }?.readLines().orEmpty().map { it.toLong() }
    } finally {
      stub.deleteRecursively()
    }
  }

  // Runs a step's script as GitHub runs one whose shell is bash, and gives its exit code and what it printed.
  private fun runScript(
    script: String,
    environment: List<Pair<String, String>>,
  ): Pair<Int, String> {
    val process =
      ProcessBuilder(["bash", "--noprofile", "--norc", "-eo", "pipefail", "-c", script])
        .redirectErrorStream(true)
        .apply { environment().putAll(environment) }
        .start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    withClue(output) { process.waitFor(SCRIPT_TIMEOUT_SECS, TimeUnit.SECONDS) shouldBe true }
    return process.exitValue() to output
  }

  // A workflow run, as the Actions API lists it.
  private class WorkflowRun(
    val id: Long,
    val created: Instant,
    val status: String,
    val conclusion: String?,
  ) {
    fun json() =
      """{"id": $id, "created_at": "${created.truncatedTo(ChronoUnit.SECONDS)}", "status": "$status", """ +
        """"conclusion": ${conclusion?.let { "\"$it\"" }}, "name": "CI"}"""
  }

  private fun YamlNode.has(key: String) = (this as YamlMap).get<YamlNode>(key) != null

  private fun YamlNode.scalar() = (this as YamlScalar).content

  // The value a step gives one of its action's inputs, if it gives one.
  private fun YamlNode.input(key: String) = (this as YamlMap).get<YamlMap>("with")?.get<YamlScalar>(key)?.content

  companion object {
    private const val WORKFLOWS_DIR = ".github/workflows"
    private const val MAKEFILE = "Makefile"
    private const val CONTAINER_TEST_SUPPORT =
      "src/test/kotlin/io/prometheus/containers/support/ContainerTestSupport.kt"
    private const val DEMOS_DIR = "demos"
    private const val DEMO_COMPOSE = "docker/compose.yml"
    private const val BASICS_DEMO_COMPOSE = "$DEMOS_DIR/basics/$DEMO_COMPOSE"
    private const val NETWORK_DEMO_COMPOSE = "$DEMOS_DIR/network/$DEMO_COMPOSE"
    private val KUBERNETES_DEMO_IMAGE_DIRS = ["$DEMOS_DIR/kubernetes/k8s", "$DEMOS_DIR/kubernetes/kind"]
    private val YAML_EXTENSIONS: Set<String> = ["yaml", "yml"]
    private const val SETUP_UV = "astral-sh/setup-uv@"
    private const val CACHE = "actions/cache@"
    private const val SETUP_GRADLE = "gradle/actions/setup-gradle@"
    private const val SAVE_ON_RUN_BRANCHES =
      "\${{ github.ref != 'refs/heads/develop' && github.ref != 'refs/heads/master' }}"
    private const val DOCS_WORKFLOW = "docs.yml"
    private const val UPLOAD_PAGES = "actions/upload-pages-artifact@"
    private const val DISPATCH_ONLY = "github.event_name == 'workflow_dispatch'"
    private const val SKIPS_OWNERS_PULL_REQUESTS =
      "github.event_name != 'pull_request' || github.base_ref != 'develop' || " +
        "github.event.pull_request.user.login != github.repository_owner"
    private const val IMAGE_SCAN_JOB = "security.yml/image-scan"

    // The concurrency groups of the workflows a push runs: a pull request's runs share one, in which a newer push to it
    // cancels them, and a push's run, or a manual or scheduled one, has its own.
    private const val NEWEST_OF_PULL_REQUEST =
      "\${{ github.workflow }}-\${{ github.event.pull_request.number || github.run_id }}"
    private const val DEPLOYS_QUEUE =
      "pages-\${{ github.event_name == 'workflow_dispatch' && 'deploy' || github.run_id }}"

    // The gh calls the cleanup makes on runs: it lists $STUB_DIR/runs.json through jq, which gh has built in, and
    // writes each run it's told to delete to $STUB_DIR/deleted.
    private val GH_STUB =
      $$"""
      #!/bin/sh
      command -v jq >/dev/null || { echo "the stub gh needs jq" >&2; exit 2; }
      case "$*" in
      "api --paginate repos/owner/repo/actions/runs?per_page=100 --jq "*) jq -r "$5" "$STUB_DIR/runs.json" ;;
      "api -X DELETE repos/owner/repo/actions/runs/"*) echo "${4##*/}" >> "$STUB_DIR/deleted" ;;
      *) echo "stub gh: $*" >&2; exit 2 ;;
      esac
      """.trimIndent() + "\n"
    private const val IF_SCANNING = "env.SCAN == 'true'"
    private const val IF_IMAGE_BUILT = "steps.image.outcome == 'success'"
    private const val DEPENDABOT = ".github/dependabot.yml"
    private const val GRADLE_ECOSYSTEM = "gradle"
    private const val WRAPPER_PROPERTIES = "gradle/wrapper/gradle-wrapper.properties"
    private const val BASE_BRANCH_WORKFLOW = "base-branch.yml"
    private const val PUSH = "push"
    private const val PULL_REQUEST = "pull_request"
    private const val DEVELOP = "develop"
    private const val MASTER = "master"
    private val RUN_BRANCHES: Set<String> = [DEVELOP, MASTER]
    private const val SCRIPT_TIMEOUT_SECS = 10L

    // A push that could replace master's history rather than fast-forward it.
    private val FORCED_PUSH = Regex("""--force|\s-f\b|["\s]\+""")

    // A Makefile assignment, by any of make's operators
    private val MAKE_ASSIGNMENT = Regex("""(?m)^([A-Z][A-Z0-9_]*) (?:::|[:?+!])?= (.*)$""")

    // ZIZMOR_IMAGE's tag, zizmor's version, and the action the zizmor workflow runs it with
    private val ZIZMOR_TAG = Regex("""^ghcr\.io/zizmorcore/zizmor:([^@]+)@""")
    private const val ZIZMOR_ACTION = "zizmorcore/zizmor-action@"

    // The nginx demo's compose file, and the image its agent-legacy service runs
    private const val NGINX_DEMO_DIR = "$DEMOS_DIR/nginx/docker"
    private const val NGINX_DEMO_COMPOSE = "$NGINX_DEMO_DIR/compose.yml"
    private val LEGACY_AGENT_IMAGE = Regex("""(?m)^ {2}agent-legacy:\n(?: {4}.*\n)*? {4}image: (\S+)""")

    // RELEASE_REQUIRED_JOBS' value, with the lines it continues onto, and a line's backslash-newline, which make reads
    // as a space.
    private val REQUIRED_JOBS = Regex("""(?m)^RELEASE_REQUIRED_JOBS := ((?:[^\n]*\\\n)*[^\n]*)""")
    private val CONTINUATION = Regex("""\\\n\s*""")

    // A matrix variable in a job's name, ${{ matrix.<variable> }}.
    private val MATRIX_VARIABLE = Regex("""\$\{\{\s*matrix\.([\w-]+)\s*}}""")

    // A `const val` whose name ends in _IMAGE, with its string on the same line or the next.
    private val CONTAINER_IMAGE = Regex("""const val ([A-Z][A-Z0-9_]*_IMAGE) =\s*"([^"]*)"""")

    // An `image:` key's value: a compose service's, a Kubernetes container's, or a kind node's.
    private val YAML_IMAGE = Regex("""(?m)^\s+image: (\S+)""")
    private val DIGEST_PINNED = Regex("""\S+:\S+@sha256:[0-9a-f]{64}""")

    // Where the Dockerfiles are, and what under them a build writes, which holds none of them.
    private val DOCKERFILE_DIRS = ["etc/docker", "demos", "nginx"]
    private val BUILD_OUTPUT_DIRS = setOf("build", ".gradle", ".kotlin", "target", "node_modules")
    private const val DOCKERFILE = "Dockerfile"
    private const val SCRATCH = "scratch"
    private const val PROXY_DOCKERFILE = "etc/docker/proxy.Dockerfile"
    private const val NGINX_EXAMPLE_DOCKERFILE = "nginx/docker/Dockerfile"

    // A FROM instruction's image, past any --platform flag, and the name of the stage it starts, if it names one.
    private val FROM_LINE = Regex("""(?mi)^FROM\s+(?:--\S+\s+)*(\S+)(?:\s+AS\s+(\S+))?""")
  }
}
