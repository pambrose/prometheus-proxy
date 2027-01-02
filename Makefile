.PHONY: default help stop clean clean-all stubs build tibuild refresh jars \
        tests medium-tests xxl-tests nh-tests ip-tests netty-tests tls-tests \
        lincheck-tests llm-evals llm-evals-check tla-checks tla-checks-full lean-checks check-rules helm-lint \
        zizmor advisories codescene go-proto go-check go-conformance _go \
        rust-proto rust-check rust-conformance _rust _protoc \
        container-tests helm-smoke scaling-tests load-tests all-tests ci ci-build pre-merge js-check js-tests consumer-check spring-boot-demo-check ktor-demo-check \
        plain-kotlin-demo-check go-demo-check rust-demo-check demos-up demos-up-local demos-down screenshots \
        _publish-consumer-check regen-certs \
        docker-build docker-scan docker-clean docker-clean-dry \
        all-scaling scaling-paths scaling-agents scaling-payload scaling-consolidated scaling-concurrency scaling-soak \
        coverage coverage-html coverage-xml coverage-log coverage-verify \
        coverage-open coverage-packages coverage-clean reports site-version gh-docs \
        gh-status tsconfig distro docker-push docker-verify homebrew-formulae release release-check _confirm-release \
        go-release go-release-check _confirm-go-release rust-release rust-release-check _confirm-rust-release \
        _check-agent-release _fetch-agent-tags _check-release-checkout _check-release-commit _check-release-tag \
        _check-ci-jobs \
        _check-rust-crate _check-go-agent \
        _tag-head \
        release-tag tree depends lint detekt detekt-baseline \
        versions versions-all kdocs clean-site check-site upgrade-site build-site site readme-diagram \
        publish-local publish-local-snapshot publish-snapshot publish-maven-central \
        upgrade-wrapper _check-gpg-env _check-maven-central-env _require-version _require-gradle-version \
        _tla-tools _check-demos-pull-release _check-changelogs _check-version-files github-release github-release-notes \
        release-sums _check-load-vars _go-load-farm _rust-load-farm

# No built-in suffix rules, so a mistyped target fails rather than make building it from a file beside it: make's
# own rule turned demo.sh into a copy named demo for `make demo`.
.SUFFIXES:

VERSION := $(shell sed -n 's/^version=\(.*\)/\1/p' gradle.properties)
# The snapshot targets' version: VERSION with one -SNAPSHOT suffix, whether or not gradle.properties already has it.
SNAPSHOT_VERSION := $(patsubst %-SNAPSHOT,%,$(VERSION))-SNAPSHOT
GRADLE_VERSION := $(shell sed -n 's/^gradle-wrapper = "\(.*\)"/\1/p' gradle/libs.versions.toml)

GRADLE := ./gradlew
TSCFG_VERSION := 1.2.5
PLATFORMS := linux/amd64,linux/arm64,linux/s390x,linux/ppc64le
IMAGE_PREFIX := pambrose/prometheus
# The tag docker-build gives the images it loads into the local Docker for docker-scan: prometheus-proxy:local and
# prometheus-agent:local. They aren't $(IMAGE_PREFIX) images, so a stray `docker push` can't send one to Docker Hub.
LOCAL_IMAGE_TAG := local
# OCI labels for the published images: the version, commit, and source that tools reading an image's labels show. The
# distroless base sets no labels, so these and the Dockerfiles' maintainer are all the images carry.
IMAGE_LABELS = --label org.opencontainers.image.version=$(VERSION) \
	--label org.opencontainers.image.revision=$(shell git rev-parse HEAD) \
	--label org.opencontainers.image.source=https://github.com/pambrose/prometheus-proxy
# The attestations docker-push gives each published image's platforms, which docker-verify requires: an SBOM of what it
# holds, and the full provenance of its build. The GitHub release's signed SHA256SUMS gives each image's digest, which
# covers them (December 4 audit, #8).
IMAGE_ATTESTATIONS := --sbom=true --provenance=mode=max
# A local clone of pambrose/homebrew-tap, which `make homebrew-formulae` writes the formulae into. Each formula's
# source is etc/homebrew/<name>.rb and installs the release jar of the same name.
HOMEBREW_TAP_DIR ?= ../homebrew-tap
HOMEBREW_FORMULAE := prometheus-agent prometheus-proxy
# `make release` publishes only from a clean, up-to-date checkout of this branch whose GitHub CI has passed: develop,
# where pull requests go, or master for a hotfix (docs/RELEASE.md's Hotfixes).
RELEASE_BRANCH ?= develop
# The default branch, which holds the last release: GitHub shows it to visitors (the README, the files the docs site
# links to, and the Claude Code plugin's marketplace), and gh-docs deploys the site from it. make release fast-forwards
# it to the release (release-promote), and nothing else moves it but a hotfix.
RELEASED_BRANCH := master
# The artifacts every publish releases to Maven Central, as com.pambrose:<artifact>, at one version: the agent, the
# Spring Boot starter (spring-boot-starter/), and the Ktor plugin (ktor-plugin/). release-check, the release's
# confirmation, and the version checks read them from here.
MAVEN_ARTIFACTS := prometheus-proxy prometheus-proxy-spring-boot-starter prometheus-proxy-ktor
MAVEN_CENTRAL_URL := https://repo1.maven.org/maven2/com/pambrose
# The artifacts as an extended regex alternation, (prometheus-proxy|...)
empty :=
space := $(empty) $(empty)
MAVEN_ARTIFACTS_PATTERN := ($(subst $(space),|,$(MAVEN_ARTIFACTS)))
# The files step 2 of docs/RELEASE.md bumps to the new version; release-check fails if one doesn't mention VERSION, or
# still has the previous release's version where step 2 bumps it. Keep this list in step with that step.
RELEASE_VERSION_FILES := README.md llms.txt etc/compose/proxy.yml examples/cloud-proxy/docker-compose.yml \
	charts/prometheus-proxy/Chart.yaml charts/prometheus-agent/Chart.yaml \
	website/prometheus-proxy/docs/getting-started.md website/prometheus-proxy/docs/docker.md \
	website/prometheus-proxy/docs/grafana.md \
	src/test/kotlin/website/DockerExamples.txt src/test/kotlin/website/GettingStarted.txt \
	src/test/kotlin/website/ConfigExamples.txt \
	src/test/kotlin/website/EmbeddedAgentExamples.txt src/test/kotlin/website/KubernetesExamples.txt \
	docs/RELEASE.md .claude/skills/publishing-release/SKILL.md \
	plugins/prometheus-proxy/.claude-plugin/plugin.json plugins/prometheus-proxy/skills/prometheus-proxy/SKILL.md \
	plugins/prometheus-proxy/skills/prometheus-proxy/references/embedding.md \
	plugins/prometheus-proxy/skills/prometheus-proxy/references/standalone.md \
	plugins/prometheus-proxy/evals/docker-tls/graders/criteria.md \
	plugins/prometheus-proxy/evals/ktor-plugin/graders/criteria-build.md \
	plugins/prometheus-proxy/evals/plain-java/graders/criteria-build.md \
	plugins/prometheus-proxy/evals/spring-boot-starter/graders/criteria-build.md \
	demos/basics/README.md demos/network/README.md demos/nginx/README.md demos/kubernetes/README.md \
	demos/ktor/README.md demos/spring-boot/README.md demos/spring-boot/app/pom.xml demos/plain-kotlin/README.md \
	demos/go/README.md demos/rust/README.md \
	website/prometheus-proxy/docs/basics-demo.md website/prometheus-proxy/docs/network-demo.md \
	website/prometheus-proxy/docs/nginx-demo.md website/prometheus-proxy/docs/kubernetes-demo.md \
	website/prometheus-proxy/docs/ktor-demo.md website/prometheus-proxy/docs/spring-boot-demo.md \
	website/prometheus-proxy/docs/plain-kotlin-demo.md website/prometheus-proxy/docs/go-demo.md \
	website/prometheus-proxy/docs/rust-demo.md
# The CI jobs that must have passed for the release commit, as workflow-file/job-name, separated by semicolons since job
# names can hold spaces. make release itself runs only the tests (all-tests, which takes in the container suite, the
# full TLA+ checks, and the Lean proofs) and the distro build, so these are what cover the coverage floors, the alerting
# rules, the Helm charts and their install into kind, the docs site build, what a Maven build that embeds the agent gets
# from the POM about to be published (consumer-check), and the image and workflow scans; ci.yml/tla and the container
# suite are here too, so a commit CI failed them on stops first. The site builds are here because make release ends by
# deploying the site, so a commit whose site doesn't build stops before anything is published: ci.yml/docs-site builds
# the site as a pull request does, and docs.yml/build builds it and the KDocs as the deploy that make gh-docs starts
# does. The workflow file tells apart jobs with the same name, such as ci.yml's and docs.yml's build. Renaming one of
# these jobs, or adding a check a release should wait for, means updating this list (CiHygieneTest checks each is a job
# a workflow runs). security.yml/codeql is out while security.yml skips it, until a CodeQL release reads Kotlin 2.5; it
# comes back with that codeql-action bump.
RELEASE_REQUIRED_JOBS := ci.yml/build;ci.yml/tla;ci.yml/rules;ci.yml/helm;ci.yml/docs-site;ci.yml/consumer-check;ci.yml/go;\
	ci.yml/rust;docs.yml/build;container-tests.yml/container-tests;container-tests.yml/helm-smoke;\
	security.yml/image-scan (proxy);security.yml/image-scan (agent);zizmor.yml/code-scanning
WEBSITE_DIR := website
SITE_DIR := $(WEBSITE_DIR)/prometheus-proxy
# Where site-version looks: the docs site's pages, the snippet directories zensical.toml's snippets base_path names, and
# examples/, which its last entry, the repo root, gives the site, and whose cloud-proxy/docker-compose.yml the Cloud
# Platforms page shows with an image tag. The rest the repo root gives the site, grafana/ and sources from the demos'
# apps, the Ktor plugin's and Spring Boot starter's tests, and src/test/kotlin/hosts, names no version
# (SiteVersionTest checks every file a page includes).
SITE_VERSION_SOURCES := $(SITE_DIR)/docs src/test/kotlin/website src/test/java/website examples

# The customer demos, whose Prometheus configs and rules check-rules validates: the basics demo, with the proxy's
# dashboard and Grafana; the network between the agents and the proxies; nginx between them; the Helm charts deployed on
# two kind clusters; and the agent embedded in a Ktor app, in a Spring Boot app, in a plain Kotlin program with no HTTP
# server, and in a Go program. Each demo under demos/ is self-contained, with its own Makefile for starting and stopping
# it (`make -C demos/<name> help`); this one's only demo targets, demos-up, demos-up-local, and demos-down, run those
# Makefiles' up, up-local, and down for every demo.
BASICS_DEMO_DIR := demos/basics
NETWORK_DEMO_DIR := demos/network
NGINX_DEMO_DIR := demos/nginx
KUBERNETES_DEMO_DIR := demos/kubernetes
KTOR_DEMO_DIR := demos/ktor
SPRING_BOOT_DEMO_DIR := demos/spring-boot
PLAIN_KOTLIN_DEMO_DIR := demos/plain-kotlin
GO_DEMO_DIR := demos/go
RUST_DEMO_DIR := demos/rust
# The demos demos-up, demos-up-local, and demos-down run, in that order: the Kubernetes demo, which needs kind, kubectl,
# and Helm too, last.
DEMOS := basics network nginx ktor spring-boot plain-kotlin go rust kubernetes

# Runs a target of every demo's own Makefile, one after another: $(call run_demos,<target>). A demo that fails doesn't
# stop the rest; the failed ones are listed at the end.
define run_demos
@failed=; for demo in $(DEMOS); do \
	printf '\n\033[1;36m==> make -C demos/%s %s\033[0m\n\n' $$demo $(1); \
	$(MAKE) --no-print-directory -C demos/$$demo $(1) || failed="$$failed $$demo"; \
done; \
[ -z "$$failed" ] || { echo "ERROR: make $(1) failed in:$$failed" >&2; exit 1; }
endef

# TLA+ model checking (specs/tla). The tools jar is git-ignored, and downloaded when it's missing or doesn't match
# TLA_SHA256; TLC's working states go under build/.
TLA_VERSION := 1.7.4
# SHA-256 of that release's tla2tools.jar, recorded when it was pinned (GitHub publishes no digest for the asset); a
# download that doesn't match is refused. Update it together with TLA_VERSION.
TLA_SHA256 := 936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88
TLA_DIR := specs/tla
TLA_JAR := $(TLA_DIR)/tla2tools.jar
TLC = cd $(TLA_DIR) && java -XX:+UseParallelGC -cp tla2tools.jar tlc2.TLC -workers auto -deadlock -cleanup

# The Go agent (go/), a module of its own with its own tests, whose messages `make go-proto` generates from the proxy's
# proto with this protoc, downloaded under build/ when it's missing. The SHA-256s are the release's zips', as GitHub
# gives them; a download that doesn't match is refused. Update them together with PROTOC_VERSION, then run go-proto.
GO_DIR := go
# The module go-release publishes
GO_MODULE := github.com/pambrose/prometheus-proxy/go
# What of the module a program with the agent in it gets, as git's pathspecs: all but its tests and their testdata, the
# programs that test it, the examples, which are a module of their own, and the files Go doesn't build a dependency from
GO_AGENT_FILES := $(GO_DIR) ':(exclude,glob)$(GO_DIR)/**/*_test.go' \
	':(exclude,glob)$(GO_DIR)/**/testdata/**' ':!$(GO_DIR)/internal/conformance' \
	':!$(GO_DIR)/internal/loadfarm' ':!$(GO_DIR)/examples' ':!$(GO_DIR)/internal/pb/generate.sh' \
	':!$(GO_DIR)/README.md' ':!$(GO_DIR)/go.sum'
RUST_DIR := rust
# The crate rust-release publishes, and crates.io's index, whose file on it _check-rust-crate reads
RUST_CRATE := prometheus-proxy-agent
CRATES_INDEX_URL := https://index.crates.io
PROTOC_VERSION := 36.2
PROTOC_SHA256_osx-universal_binary := 83d0dc80672f53486f54299bca6177159f9cad1fd54d4d3143eeea53c4423e1b
PROTOC_SHA256_linux-x86_64 := 121f6c7afe1d4d0e3ea6aab9432038599250134cbf4474cb1167d2c7decd4278
PROTOC_SHA256_linux-aarch_64 := 8b8f18bd2b30346efbc698dd5a73dd7c805f3ef8380f6dfc95c768f3f1852f6a
PROTOC_PLATFORM = $(if $(filter Darwin,$(shell uname -s)),osx-universal_binary,linux-$(patsubst aarch64,aarch_64,$(shell uname -m)))
PROTOC_DIR = build/protoc/$(PROTOC_VERSION)-$(PROTOC_PLATFORM)
PROTOC = $(PROTOC_DIR)/bin/protoc

# The tool images below are pinned by digest as well as tag, so a re-pushed tag can't change what make and CI run
# without a diff here. Each digest is the image's multi-platform index (`docker buildx imagetools inspect <image:tag>`
# prints it); update the tag and digest together.

# The Prometheus image whose promtool checks grafana/alerts.yml. The same image, digest included, as
# ContainerTestSupport.PROMETHEUS_IMAGE, the Prometheus the container suite scrapes through (CiHygieneTest checks).
PROMETHEUS_IMAGE := prom/prometheus:v3.14.0@sha256:5ce7540c3c00ef4ab0c9d2c995c6a5b9c421f44b4a115d97a2c7af3b1c21cbb0

# The alerting rules the website's Running in Production page gives for a high-availability pair of proxies
HA_PAIR_RULES := src/test/kotlin/website/HaPairAlerts.yml

# The Docker CLI image, with its compose plugin, in which `make llm-evals-check` runs `docker compose config` on a
# compose file a coding agent wrote, with no network and only the run's files mounted.
COMPOSE_IMAGE := docker:29.10.1-cli@sha256:4e60c31615e83523afbb59773b25d055c0da9edcd5f80a4c6a6eebad49de1a25

# Helm chart checks (charts/): lint each chart with every values file in its ci/ directory, then validate the rendered
# manifests against the Kubernetes schemas and, for the ServiceMonitor, the Prometheus Operator CRD's.
HELM_IMAGE := alpine/helm:3.22.0@sha256:70ed3f7b02ab2eee12aa520ad6870305db8a82516b07aff62f5656c657a26e2a
KUBECONFORM_IMAGE := ghcr.io/yannh/kubeconform:v0.8.0@sha256:faffaf43f95aa6425306e1ab8d6fcad72acb9049158f38e574c085ea1ec0f64e
KUBERNETES_VERSION := 1.30.0
# Where kubeconform finds a kind's schema: its default catalog, for Kubernetes' kinds, and datreeio's, for CRDs. Each is
# at a fixed commit (2026-12-17 and 2026-10-25), not its main branch, which changed the CRDs' without a diff here.
KUBERNETES_SCHEMAS_COMMIT := d1c4696e4196b30341bd6831f1eaead0585ce936
KUBERNETES_SCHEMA := yannh/kubernetes-json-schema/$(KUBERNETES_SCHEMAS_COMMIT)/{{.NormalizedKubernetesVersion}}-standalone{{.StrictSuffix}}/{{.ResourceKind}}{{.KindSuffix}}
CRD_SCHEMAS_COMMIT := 3eb90d47aba8d61919d4419dd38301536e32a94b
CRD_SCHEMA := datreeio/CRDs-catalog/$(CRD_SCHEMAS_COMMIT)/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}
CRD_SCHEMAS := https://raw.githubusercontent.com/$(CRD_SCHEMA).json
# The same two as one location, for helm-lint. Given two, kubeconform would ask the first for the ServiceMonitor's on
# every run, as KUBECONFORM_CACHE keeps the schemas it downloads, but not a 404.
CHART_SCHEMAS := https://raw.githubusercontent.com/{{if eq .Group "monitoring.coreos.com"}}$(CRD_SCHEMA){{else}}$(KUBERNETES_SCHEMA){{end}}.json
# CI keeps this directory from one run to the next (ci.yml's helm job), since GitHub refuses some of the runners'
# downloads, which failed the job.
KUBECONFORM_CACHE := build/kubeconform
CHARTS := prometheus-proxy prometheus-agent

# The jobs of the CI workflow (.github/workflows/ci.yml) that `make ci` runs, quickest first; build-site is its docs-site
# job, and ci-build its build job. Keep the list, and ci-build's steps, in step with that workflow.
CI_JOBS := go-check go-demo-check rust-check rust-demo-check tla-checks check-rules helm-lint build-site go-conformance rust-conformance \
	consumer-check spring-boot-demo-check ktor-demo-check plain-kotlin-demo-check ci-build

# What `make pre-merge` runs: CI's jobs and container-tests.yml's two, so every job that skips the repository owner's own
# pull requests into develop (ci.yml says which, and why) can run here before the merge (CiHygieneTest checks), but not
# security.yml's image scan. It's run by hand, for a change that seems to need it: the push to develop runs the same
# jobs on GitHub after every merge.
PRE_MERGE_JOBS := $(CI_JOBS) container-tests helm-smoke

# Runs targets of this Makefile one after another: $(call run_jobs,<targets>,<what they are>). One that fails doesn't
# stop the rest, as in CI, where they run in parallel; the failed ones are listed at the end.
define run_jobs
@failed=; for job in $(1); do \
	printf '\n\033[1;36m==> make %s\033[0m\n\n' $$job; \
	$(MAKE) --no-print-directory $$job || failed="$$failed $$job"; \
done; \
[ -z "$$failed" ] || { echo "ERROR: $(2) failed:$$failed" >&2; exit 1; }; \
echo "$(2) passed: $(1)"
endef

# The kind cluster make helm-smoke creates and deletes, and the tag of the images it builds and loads into it.
HELM_SMOKE_CLUSTER := helm-smoke
HELM_SMOKE_TAG := smoke

# The version consumer-check publishes to the local Maven repository and builds against. Never a released version,
# which the local repository may already hold from Maven Central, so the check always reads what this checkout builds.
CONSUMER_CHECK_VERSION := $(patsubst %-SNAPSHOT,%,$(VERSION))-consumer-check-SNAPSHOT

# zizmor audits the GitHub Actions workflows and dependabot.yml. The same version as .github/workflows/zizmor.yml;
# update the two together. zizmor-action installs zizmor from hash-pinned wheels, not this image, so the digest here is
# the image's own multi-platform index, as above.
ZIZMOR_IMAGE := ghcr.io/zizmorcore/zizmor:1.31.1@sha256:42d409dbb851d4c5d35a058cf042b828bea1e3f2884378c526eb0974780e18d9

# What codescene compares this checkout with: the merge base of HEAD and this ref, as of the last fetch, where a pull
# request's check starts from. Pull requests go to develop; set it to origin/master for a hotfix branch.
CODESCENE_BASE ?= origin/develop
# The paths codescene leaves out, as the CodeScene check does: test code.
CODESCENE_EXCLUDE := (^|/)src/test/

# Banner printed at the start of every scaling target, so a long `all-scaling` run makes it obvious
# which preset is executing at any moment (they look alike in Gradle's output otherwise).
SCALING_BANNER = printf '\n\033[1;36m==> make %s\033[0m -- %s\n\n'

# SCALE_* knobs honored by `scaling-tests`. Single source of truth: used both to forward the
# non-empty ones to Gradle and to render them in the banner.
SCALE_VARS = SCALE_AGENTS SCALE_ENDPOINTS_PER_AGENT SCALE_SERIES_PER_ENDPOINT \
             SCALE_CONSOLIDATED_AGENTS SCALE_CONCURRENT SCALE_CONCURRENCY_LIMIT TEST_MAX_HEAP_SIZE
SCALE_SETTINGS = $(strip $(foreach v,$(SCALE_VARS),$(if $($(v)),$(v)=$($(v)))))

# The key that signs every release, by its fingerprint: Maven Central's signatures and the GitHub release's
# SHA256SUMS.asc are made with it, and the security guide's Verifying a Release section gives it (ReleaseCheckTest).
RELEASE_KEY_FINGERPRINT := D2785BD75B11AC5F2C3CE3A4B91796202183BA57

# The publishing builds sign as the maintainer's other projects do: with the key GPG_SIGNING_KEY_ID names, exported
# from gpg, which asks for its passphrase in the terminal, and given to Gradle in memory with that passphrase, from the
# keychain entry gradle-signing-password (account gpg-signing). Each build signs every publication only when given the
# key, so publish-local, without it, publishes unsigned.
GPG_ENV = \
	ORG_GRADLE_PROJECT_signingInMemoryKey="$$(gpg --armor --export-secret-keys "$$GPG_SIGNING_KEY_ID")" \
	ORG_GRADLE_PROJECT_signingInMemoryKeyId="$$GPG_SIGNING_KEY_ID" \
	ORG_GRADLE_PROJECT_signingInMemoryKeyPassword="$$(security find-generic-password -a "gpg-signing" -s "gradle-signing-password" -w)"

# A shell test of whether $(2) is a good signature of $(1) by the release key: the last field of gpg's VALIDSIG status
# line is the signing key's primary fingerprint, so any other key in the keyring fails it.
release_signature_ok = gpg --status-fd 1 --verify $(2) $(1) 2>/dev/null | grep -Eq '^\[GNUPG:\] VALIDSIG .* $(RELEASE_KEY_FINGERPRINT)$$'

# Maven Central's credentials, a user token's name and password from central.sonatype.com, from the macOS keychain, as
# the signing key's passphrase is: the maven-central-username and maven-central-password entries (account
# maven-central), shared by every repository that publishes this way. They reach only the publishing commands, as the
# vanniktech plugin's mavenCentralUsername and mavenCentralPassword, never ~/.gradle/gradle.properties, which every
# Gradle build on the machine is given. Add them once with
#   security add-generic-password -a maven-central -s maven-central-username -U -w
#   security add-generic-password -a maven-central -s maven-central-password -U -w
# each of which asks for the value, so it stays out of the shell's history.
MAVEN_CENTRAL_ENV = \
	ORG_GRADLE_PROJECT_mavenCentralUsername="$$(security find-generic-password -a "maven-central" -s "maven-central-username" -w)" \
	ORG_GRADLE_PROJECT_mavenCentralPassword="$$(security find-generic-password -a "maven-central" -s "maven-central-password" -w)"

default: help

help:  ## Show this help (list of targets)
	@awk 'BEGIN {FS = ":.*?## "; printf "Usage: make <target>\n\nTargets:\n"} \
		/^[a-zA-Z0-9_-]+:.*?## / {printf "  \033[36m%-24s\033[0m %s\n", $$1, $$2}' $(MAKEFILE_LIST)

stop:  ## Stop the running Gradle daemon
	$(GRADLE) --stop

clean:  ## Remove Gradle build outputs
	$(GRADLE) clean

clean-all: clean clean-site  ## clean + remove .gradle cache and docs site
	rm -rf .gradle

stubs:  ## Regenerate gRPC/protobuf stubs
	$(GRADLE) generateProto

# The protobuf plugin runs generateProto before compiling, so the build targets don't name it; `make stubs` still
# regenerates the stubs on their own.
build:  ## Clean build without tests
	$(GRADLE) clean build -x test

# `ti*` tasks are contributed by the org.barfuin.gradle.taskinfo plugin;
# `tiTree` prints the task graph for the requested build invocation.
tibuild:  ## Build with taskinfo task tree
	$(GRADLE) clean tiTree build -x test

lint:  ## Run kotlinter and detekt
	$(GRADLE) lintKotlin detekt

detekt:  ## Run detekt static analysis
	$(GRADLE) detekt

detekt-baseline:  ## Refresh detekt baseline
	$(GRADLE) detektBaseline

refresh:  ## Refresh dependencies
	$(GRADLE) --refresh-dependencies

jars:  ## Build the prometheus-{agent,proxy} fat jars
	$(GRADLE) agentJar proxyJar

# --rerun runs the tests, in their two partitions (unitTest and harnessTest; see configureTestPartitions in
# build.gradle.kts), even when nothing they read changed; the other tasks of check, lint and detekt among them, run only
# when theirs did. --rerun-tasks, used before, also recompiled everything from scratch on every run.
tests:  ## Run every check, lint and tests, rerunning the tests, without the Lincheck and container specs (all-tests runs them)
	$(GRADLE) check unitTest --rerun harnessTest --rerun

medium-tests:  ## make tests with the MEDIUM harness profile (a load run: 1000 sequential scrapes per transport)
	$(GRADLE) check unitTest --rerun harnessTest --rerun -PharnessConfig=MEDIUM

xxl-tests:  ## make tests with the XXLARGE harness profile
	$(GRADLE) check unitTest --rerun harnessTest --rerun -PharnessConfig=XXLARGE

nh-tests:  ## Run every spec outside the harness
	$(GRADLE) unitTest

ip-tests:  ## Run in-process harness tests
	$(GRADLE) test --tests "io.prometheus.harness.InProcess*"

netty-tests:  ## Run Netty harness tests
	$(GRADLE) test --tests "io.prometheus.harness.Netty*"

tls-tests:  ## Run TLS harness tests
	$(GRADLE) test --tests "io.prometheus.harness.Tls*"

lincheck-tests:  ## Run the Lincheck concurrency tests (excluded from the default test run)
	$(GRADLE) test -PkotestTags=Lincheck --tests "*LincheckTest"

# LOAD_* knobs honored by `load-tests` (LoadProfile.fromEnvironment): forwarded to Gradle when set, and shown in the
# banner.
LOAD_VARS = LOAD_PROFILE LOAD_AGENT LOAD_PROXY_HEAP LOAD_FARM_HEAP LOAD_AGENTS_PER_FARM LOAD_DURATION_SCALE \
            LOAD_P99_MS LOAD_TARGETS LOAD_JFR TEST_MAX_HEAP_SIZE
LOAD_SETTINGS = $(strip $(foreach v,$(LOAD_VARS),$(if $($(v)),$(v)=$($(v)))))
LOAD_REPORTS = build/reports/load
# The LOAD_ variables given on make's command line that aren't settings, which _check-load-vars refuses: a misspelled
# one, or a name of the Makefile's own, such as LOAD_SETTINGS, which a value given replaced, so the banner showed it
# while the run took the small profile. One from the environment is left alone: it can't replace the Makefile's own,
# so the banner still shows what the run takes, and a shell may hold LOAD_ variables of other tools.
UNREAD_LOAD_VARS = $(strip $(foreach v,$(filter-out $(LOAD_VARS),$(filter LOAD_%,$(.VARIABLES))),$(if \
                   $(filter command,$(origin $(v))),$(v))))

# Fails, naming the variables it doesn't read and the settings it does, before a run with any of UNREAD_LOAD_VARS.
_check-load-vars:
	@if [ -n "$(UNREAD_LOAD_VARS)" ]; then \
		echo "ERROR: make load-tests doesn't read $(UNREAD_LOAD_VARS); its settings are" \
			"$(patsubst LOAD_PROFILE,LOAD_PROFILE=smoke|small|medium|large,$(LOAD_VARS))" >&2; \
		exit 1; \
	fi

# The programs the load harness runs Go and Rust agents in, which a run with LOAD_AGENT=go or LOAD_AGENT=rust builds
# first: Rust's optimized, as Go's always is, so the CPU a run measures is that of an agent as programs ship it.
_go-load-farm: _go
	cd $(GO_DIR) && go build -o ../build/go/loadfarm ./internal/loadfarm

_rust-load-farm: _rust
	cd $(RUST_DIR) && cargo build -q --locked --release -p loadfarm --target-dir target

# The load harness (io.prometheus.load), tagged Load so no other run includes it, then the summary of the report this
# run wrote: one newer than the marker it touches first, so a run that failed before writing one shows no old one.
load-tests: _check-load-vars $(patsubst %,_%-load-farm,$(filter go rust,$(LOAD_AGENT)))  ## Run the load harness that proves the proxy and agents scale (LOAD_PROFILE=smoke|small|medium|large, LOAD_AGENT=jvm|go|rust)
	@$(SCALING_BANNER) load-tests "$(if $(LOAD_SETTINGS),$(LOAD_SETTINGS),the small profile)"
	@mkdir -p $(LOAD_REPORTS) && touch $(LOAD_REPORTS)/.started; \
	$(foreach v,$(LOAD_VARS),$(if $($(v)),$(v)="$($(v))" )) \
		$(GRADLE) test -PkotestTags=Load --tests "io.prometheus.load.LoadHarnessTest"; rc=$$?; \
	report="$$(find $(LOAD_REPORTS) -name report.md -newer $(LOAD_REPORTS)/.started | sort | tail -1)"; \
	if [ -n "$$report" ]; then \
		echo; awk '/^## / && !/^## Scenarios/ { exit } { print }' "$$report"; echo "Full report: $$report"; \
	fi; \
	exit $$rc

llm-evals:  ## Run the coding-agent evals of the prometheus-proxy skill, with and without it (runs Claude Code at a cost)
	cd plugins/prometheus-proxy && claude plugin eval . --keep-temp --trust-plugin --threshold 0 \
		--allow-tools Write Edit WebFetch WebSearch $(if $(PUBLISH),,--no-publish) $(if $(CASE),--case $(CASE)) \
		$(if $(RUNS),--runs $(RUNS)) $(if $(MODEL),--model $(MODEL)) $(if $(JUDGE_MODEL),--judge-model $(JUDGE_MODEL)) \
		$(if $(MAX_COST),--max-cost-usd $(MAX_COST)) $(if $(JOBS),-j $(JOBS)) $(if $(ABLATION),--ablation $(ABLATION))

llm-evals-check:  ## Compile and check what the newest eval pass wrote (needs mvn and Docker)
	./gradlew -q llmEvalsCheck --args="$(if $(RESULTS),--results $(RESULTS)) --helm-image $(HELM_IMAGE) \
		--kubeconform-image $(KUBECONFORM_IMAGE) --kubernetes-version $(KUBERNETES_VERSION) \
		--crd-schemas '$(CRD_SCHEMAS)' --prometheus-image $(PROMETHEUS_IMAGE) --compose-image $(COMPOSE_IMAGE)"

# $(call fetch_pinned,URL,SHA-256,FILE): downloads the URL to the file, and refuses, and removes, one whose SHA-256 isn't
# the one given. For a recipe that has run `set -e`.
fetch_pinned = curl -fsSL -o $(3) $(1); \
	echo "$(2)  $(3)" | shasum -a 256 -c - >/dev/null 2>&1 \
		|| { rm -f $(3); echo "Error: $(1) doesn't have the SHA-256 pinned for it, $(2)" >&2; exit 1; }

# Checks the jar on every run, not only after a download: as a plain file target, the jar an earlier TLA_VERSION left
# stayed in use after TLA_VERSION and TLA_SHA256 moved on, while CI downloaded the new one. A jar that doesn't match,
# or is missing, is fetched again.
_tla-tools:
	@if ! echo "$(TLA_SHA256)  $(TLA_JAR)" | shasum -a 256 -c - >/dev/null 2>&1; then \
		set -e; \
		echo "Downloading the TLA+ tools $(TLA_VERSION) to $(TLA_JAR)"; \
		$(call fetch_pinned,https://github.com/tlaplus/tlaplus/releases/download/v$(TLA_VERSION)/tla2tools.jar,$(TLA_SHA256),$(TLA_JAR).tmp); \
		mv $(TLA_JAR).tmp $(TLA_JAR); \
	fi

tla-checks: _tla-tools  ## Model-check the TLA+ specs in specs/tla with their quick configs, as CI does (fetches the pinned TLA+ tools if needed)
	$(TLC) -metadir $(CURDIR)/build/tla/AgentFailover -config AgentFailover.cfg AgentFailover.tla
	$(TLC) -metadir $(CURDIR)/build/tla/ProxyRegistry -config ProxyRegistry.cfg ProxyRegistry.tla
	$(TLC) -metadir $(CURDIR)/build/tla/ProxyRegistryReclaim -config ProxyRegistryReclaim.cfg ProxyRegistry.tla

tla-checks-full: tla-checks  ## The quick TLA+ checks and the slower reconnect config (see specs/tla/README.md)
	$(TLC) -metadir $(CURDIR)/build/tla/ProxyRegistryReconnect -config ProxyRegistryReconnect.cfg ProxyRegistry.tla

_protoc:
	@if ! [ -x $(PROTOC) ]; then \
		set -e; \
		[ -n "$(PROTOC_SHA256_$(PROTOC_PLATFORM))" ] \
			|| { echo "Error: no protoc is pinned for $(PROTOC_PLATFORM); see PROTOC_VERSION in the Makefile" >&2; exit 1; }; \
		echo "Downloading protoc $(PROTOC_VERSION) to $(PROTOC_DIR)"; \
		rm -rf $(PROTOC_DIR).tmp; \
		mkdir -p $(PROTOC_DIR).tmp; \
		$(call fetch_pinned,https://github.com/protocolbuffers/protobuf/releases/download/v$(PROTOC_VERSION)/protoc-$(PROTOC_VERSION)-$(PROTOC_PLATFORM).zip,$(PROTOC_SHA256_$(PROTOC_PLATFORM)),$(PROTOC_DIR).tmp/protoc.zip); \
		unzip -q $(PROTOC_DIR).tmp/protoc.zip -d $(PROTOC_DIR).tmp; \
		rm $(PROTOC_DIR).tmp/protoc.zip; \
		rm -rf $(PROTOC_DIR); \
		mv $(PROTOC_DIR).tmp $(PROTOC_DIR); \
	fi

_go:
	@command -v go >/dev/null 2>&1 || { echo "Error: Go is not installed; see https://go.dev/dl" >&2; exit 1; }

go-proto: _go _protoc  ## Regenerate the Go agent's protobuf messages from the proxy's proto (needs Go)
	$(GO_DIR)/internal/pb/generate.sh $(PROTOC) $(GO_DIR)/internal/pb

# Checks one Go module: its format, its go.mod, vet, and its tests with the race detector: $(call check_go_module,<dir>)
define check_go_module
@unformatted=$$(gofmt -l $(1)); \
[ -z "$$unformatted" ] || { echo "Error: run gofmt -w $(1); it would change:" >&2; echo "$$unformatted" >&2; exit 1; }
cd $(1) && go mod tidy -diff && go vet ./... && go test -race ./...
endef

# The generated messages are compared without the comment that names the generator's version, so an update of it that
# generates the same code passes.
go-check: _go _protoc  ## Check the Go agent: its format, vet, its tests with the race detector, and its generated messages (needs Go)
	$(call check_go_module,$(GO_DIR))
	$(call check_go_module,$(GO_DIR)/examples)
	$(GO_DIR)/internal/pb/generate.sh $(PROTOC) build/go/pb
	@diff -I '^//[[:space:]]*protoc' $(GO_DIR)/internal/pb/proxy_service.pb.go build/go/pb/proxy_service.pb.go >/dev/null \
		|| { echo "Error: the Go agent's messages aren't those of the proxy's proto; run make go-proto" >&2; exit 1; }

# Also in CI's go job: checks the Go demo's truck (demos/go/app), a Go module of its own that takes the agent from this
# checkout, so a change to the agent's API that breaks the demo fails here.
go-demo-check: _go  ## Check the Go demo's truck against this checkout's agent: its format, vet, and tests (needs Go)
	$(call check_go_module,$(GO_DEMO_DIR)/app)

go-conformance: _go  ## Run the agent conformance suite (docs/AGENT_PROTOCOL.md) with the Go agent, against this checkout's proxy (needs Go)
	cd $(GO_DIR) && go build -o ../build/go/conformance ./internal/conformance
	$(GRADLE) harnessTest --tests '*AgentConformanceTest' -PconformanceAgent=build/go/conformance

# The Rust targets use the Rust that rust-toolchain.toml names, the oldest the crate supports, which rustup fetches the
# first time.
_rust:
	@command -v cargo >/dev/null 2>&1 || { echo "Error: Rust is not installed; see https://rustup.rs" >&2; exit 1; }

# Writes the Rust agent's messages to a directory: $(call generate_rust_messages,<absolute path>)
define generate_rust_messages
cd $(RUST_DIR) && PROTOC=$(CURDIR)/$(PROTOC) cargo run -q --locked -p protogen -- $(1)
endef

rust-proto: _rust _protoc  ## Regenerate the Rust agent's protobuf messages from the proxy's proto (needs Rust)
	$(call generate_rust_messages,$(CURDIR)/$(RUST_DIR)/src/pb)

# Tests and documents the Rust crate, with these features: $(call check_rust_crate,<cargo's options for them>)
define check_rust_crate
cd $(RUST_DIR) && cargo test -q --locked $(1)
cd $(RUST_DIR) && RUSTDOCFLAGS="-D warnings" cargo doc -q --locked --no-deps $(1)
endef

rust-check: _rust _protoc  ## Check the Rust agent, with its default features and with all: its format, clippy, its tests, its docs, its load farm, its package, and its generated messages (needs Rust)
	@grep -q "^channel = \"$$(sed -n 's/^rust-version = "\(.*\)"/\1/p' $(RUST_DIR)/Cargo.toml)[.\"]" rust-toolchain.toml \
		|| { echo "Error: rust-version in $(RUST_DIR)/Cargo.toml isn't the Rust of rust-toolchain.toml" >&2; exit 1; }
	cd $(RUST_DIR) && cargo fmt --all --check
	cd $(RUST_DIR) && cargo clippy -q --locked --workspace --all-targets --all-features -- -D warnings
	cd $(RUST_DIR) && cargo clippy -q --locked --all-targets -- -D warnings
	cd $(RUST_DIR) && cargo clippy -q --locked --no-default-features --features ring -- -D warnings
	$(call check_rust_crate,)
	$(call check_rust_crate,--all-features)
	cd $(RUST_DIR) && cargo test -q --locked -p loadfarm
	cd $(RUST_DIR) && cargo package -q --locked --allow-dirty --all-features --target-dir target
	$(call generate_rust_messages,$(CURDIR)/build/rust/pb)
	@diff $(RUST_DIR)/src/pb/proxy_service.rs build/rust/pb/proxy_service.rs >/dev/null \
		|| { echo "Error: the Rust agent's messages aren't those of the proxy's proto; run make rust-proto" >&2; exit 1; }

# Also in CI's rust job: checks the Rust demo's vending machine (demos/rust/app), a Cargo package of its own that takes
# the agent from this checkout, so a change to the crate's API that breaks the demo fails here. It builds in the crate's
# target directory, where rust-check has built most of what the two need: the versions their Cargo.lock files share.
rust-demo-check: _rust  ## Check the Rust demo's vending machine against this checkout's agent: its format, clippy, and tests (needs Rust)
	cd $(RUST_DEMO_DIR)/app && cargo fmt --check
	cd $(RUST_DEMO_DIR)/app && cargo clippy -q --locked --all-targets --target-dir $(CURDIR)/$(RUST_DIR)/target -- -D warnings
	cd $(RUST_DEMO_DIR)/app && cargo test -q --locked --target-dir $(CURDIR)/$(RUST_DIR)/target

rust-conformance: _rust  ## Run the agent conformance suite (docs/AGENT_PROTOCOL.md) with the Rust agent, against this checkout's proxy (needs Rust)
	cd $(RUST_DIR) && cargo build -q --locked -p conformance --target-dir target
	$(GRADLE) harnessTest --tests '*AgentConformanceTest' -PconformanceAgent=$(RUST_DIR)/target/debug/conformance

# Lean 4 proofs (specs/lean), which all-tests, and so make release, checks. Lake, which elan installs, is taken from the
# PATH or, for an elan installed without changing the PATH, from ~/.elan/bin, and looked up only when a recipe asks; it
# fetches the toolchain specs/lean/lean-toolchain pins the first time it runs. The build's files go in specs/lean/.lake,
# git-ignored.
LAKE = $(or $(shell command -v lake 2>/dev/null),$(wildcard $(HOME)/.elan/bin/lake))

lean-checks:  ## Check the Lean proofs in specs/lean (needs elan; see specs/lean/README.md)
	@test -n "$(LAKE)" || { echo "Error: lake not found; install elan (https://github.com/leanprover/elan)," \
		"which fetches the Lean toolchain specs/lean/lean-toolchain pins" >&2; exit 1; }
	cd specs/lean && $(LAKE) build

# Each demo's Prometheus config is checked as the demo's Prometheus sees it, with the rule files the demo mounts where
# its rule_files glob looks, so promtool also checks the demo's alerting rules and that the config loads them. The
# nginx, Kubernetes, Spring Boot, plain Kotlin, Go, and Rust demos' have no rules. etc/promtool's tests unit-test
# grafana/alerts.yml's rules, and those the website gives for a pair of proxies ($(HA_PAIR_RULES)), which they name by
# their path from them, so each is mounted where the checkout has it.
check-rules:  ## Validate and unit-test the alerting rules in grafana/alerts.yml and the website's for a pair of proxies, and validate each demo's Prometheus config and rules, with promtool (needs Docker)
	docker run --rm -v "$(CURDIR)/grafana/alerts.yml:/rules/alerts.yml:ro" \
		-v "$(CURDIR)/$(HA_PAIR_RULES):/rules/ha-pair-alerts.yml:ro" \
		--entrypoint promtool $(PROMETHEUS_IMAGE) check rules /rules/alerts.yml /rules/ha-pair-alerts.yml
	docker run --rm -v "$(CURDIR)/grafana:/repo/grafana:ro" -v "$(CURDIR)/etc/promtool:/repo/etc/promtool:ro" \
		-v "$(CURDIR)/$(HA_PAIR_RULES):/repo/$(HA_PAIR_RULES):ro" --entrypoint promtool $(PROMETHEUS_IMAGE) \
		test rules /repo/etc/promtool/alerts-test.yml /repo/etc/promtool/ha-pair-alerts-test.yml
	docker run --rm -v "$(CURDIR)/$(BASICS_DEMO_DIR)/prometheus/prometheus.yml:/etc/prometheus/prometheus.yml:ro" \
		-v "$(CURDIR)/$(BASICS_DEMO_DIR)/prometheus/demo-alerts.yml:/etc/prometheus/rules/demo-alerts.yml:ro" \
		-v "$(CURDIR)/grafana/alerts.yml:/etc/prometheus/rules/alerts.yml:ro" \
		--entrypoint promtool $(PROMETHEUS_IMAGE) check config /etc/prometheus/prometheus.yml
	docker run --rm -v "$(CURDIR)/$(NETWORK_DEMO_DIR)/prometheus/prometheus.yml:/etc/prometheus/prometheus.yml:ro" \
		-v "$(CURDIR)/$(NETWORK_DEMO_DIR)/prometheus/network-alerts.yml:/etc/prometheus/rules/network-alerts.yml:ro" \
		--entrypoint promtool $(PROMETHEUS_IMAGE) check config /etc/prometheus/prometheus.yml
	docker run --rm -v "$(CURDIR)/$(KTOR_DEMO_DIR)/prometheus/prometheus.yml:/etc/prometheus/prometheus.yml:ro" \
		-v "$(CURDIR)/$(KTOR_DEMO_DIR)/prometheus/ktor-alerts.yml:/etc/prometheus/rules/ktor-alerts.yml:ro" \
		-v "$(CURDIR)/grafana/alerts.yml:/etc/prometheus/rules/alerts.yml:ro" \
		--entrypoint promtool $(PROMETHEUS_IMAGE) check config /etc/prometheus/prometheus.yml
	@set -e; for demo in $(NGINX_DEMO_DIR) $(KUBERNETES_DEMO_DIR) $(SPRING_BOOT_DEMO_DIR) $(PLAIN_KOTLIN_DEMO_DIR) \
			$(GO_DEMO_DIR) $(RUST_DEMO_DIR); do \
		echo "==> $$demo"; \
		docker run --rm -v "$(CURDIR)/$$demo/prometheus/prometheus.yml:/etc/prometheus/prometheus.yml:ro" \
			--entrypoint promtool $(PROMETHEUS_IMAGE) check config /etc/prometheus/prometheus.yml; \
	done

helm-lint:  ## Lint the Helm charts and validate their rendered manifests (needs Docker)
	@mkdir -p $(KUBECONFORM_CACHE)
	@set -e; for chart in $(CHARTS); do for values in charts/$$chart/ci/*-values.yaml; do \
		echo "==> $$chart with $$(basename $$values)"; \
		docker run --rm -v "$(CURDIR)/charts:/charts:ro" $(HELM_IMAGE) lint --strict /charts/$$chart -f /$$values; \
		manifests=$$(docker run --rm -v "$(CURDIR)/charts:/charts:ro" $(HELM_IMAGE) template ci /charts/$$chart -f /$$values); \
		printf '%s\n' "$$manifests" | docker run --rm -i --user "$$(id -u):$$(id -g)" \
			-v "$(CURDIR)/$(KUBECONFORM_CACHE):/cache" $(KUBECONFORM_IMAGE) -cache /cache -strict -summary \
			-kubernetes-version $(KUBERNETES_VERSION) -schema-location '$(CHART_SCHEMAS)' -; \
		printf '%s\n' "$$manifests" | grep -q '^      automountServiceAccountToken: false$$' || \
			{ echo "Error: $$chart's pod mounts a Kubernetes API token it doesn't use (automountServiceAccountToken)" >&2; exit 1; }; \
		if [ "$$(basename $$values)" = secret-config-values.yaml ]; then \
			if printf '%s\n' "$$manifests" | grep -q '^kind: ConfigMap'; then \
				echo "Error: $$chart with existingSecret renders a ConfigMap, which would hold its config" >&2; exit 1; fi; \
			printf '%s\n' "$$manifests" | grep -q "secretName: $$chart-config" || \
				{ echo "Error: $$chart with existingSecret doesn't mount the $$chart-config Secret" >&2; exit 1; }; \
		fi; \
		if [ "$$(basename $$values)" = all-features-values.yaml ]; then \
			printf '%s\n' "$$manifests" | grep -A1 -e '- name: DASHBOARD_HOST$$' | grep -q 'value: "127.0.0.1"$$' || \
				{ echo "Error: $$chart's dashboard doesn't default to the pod's loopback (DASHBOARD_HOST)" >&2; exit 1; }; \
			printf '%s\n' "$$manifests" | grep -q '^kind: NetworkPolicy$$' || \
				{ echo "Error: $$chart with networkPolicy.enabled renders no NetworkPolicy" >&2; exit 1; }; \
			if printf '%s\n' "$$manifests" | grep -q -e '- port: dashboard$$'; then \
				echo "Error: $$chart's NetworkPolicy opens the dashboard, which listens only on the pod's loopback" >&2; \
				exit 1; fi; \
		fi; \
		if [ "$$(basename $$values)" = default-values.yaml ] && printf '%s\n' "$$manifests" | grep -q '^kind: NetworkPolicy$$'; \
			then echo "Error: $$chart renders a NetworkPolicy by default" >&2; exit 1; fi; \
		if [ $$chart = prometheus-proxy ]; then \
			paths=$$(printf '%s\n' "$$manifests" | grep -c '^    - port: http$$' || true); \
			labels=$$(printf '%s\n' "$$manifests" | grep -c '^          targetLabel: metrics_path$$' || true); \
			[ $$labels = $$paths ] || \
				{ echo "Error: $$chart's ServiceMonitor gives $$labels of its $$paths paths a metrics_path label" >&2; exit 1; }; \
			expected=0; [ "$$(basename $$values)" != all-features-values.yaml ] || expected=2; \
			protocols=$$(printf '%s\n' "$$manifests" | grep -c '^      appProtocol: tcp$$' || true); \
			[ $$protocols = $$expected ] || \
				{ echo "Error: $$chart sets appProtocol on $$protocols Services, not $$expected (agentAppProtocol)" >&2; exit 1; }; \
		fi; \
	done; done
	@refuses() { \
		chart=$$1; missing=$$2; shift 2; \
		echo "==> $$chart without $$missing"; \
		if output=$$(docker run --rm -v "$(CURDIR)/charts:/charts:ro" $(HELM_IMAGE) template ci /charts/$$chart --set $$1 2>&1); then \
			echo "Error: $$chart renders with $$1 alone, and leaves that half of its TLS out" >&2; return 1; fi; \
		printf '%s\n' "$$output" | grep -q "needs $$missing" || { printf '%s\n' "$$output" >&2; return 1; }; \
	}; \
	refuses prometheus-proxy tls.secretName tls.caFile=ca.pem && \
	refuses prometheus-agent tls.keyFile proxy.hostname=proxy:50051,tls.secretName=certs,tls.certFile=cert.pem && \
	refuses prometheus-agent tls.certFile proxy.hostname=proxy:50051,tls.secretName=certs,tls.keyFile=key.pem && \
	refuses prometheus-agent tls.secretName proxy.hostname=proxy:50051,tls.certFile=cert.pem,tls.keyFile=key.pem

# The online audits (known-vulnerable and impostor actions) need a GitHub token: GH_TOKEN, else gh's login, else they're
# skipped. The token is passed to the container by name, so it never appears on the command line; an empty GH_TOKEN
# would make zizmor exit with a usage error, so none is passed when there's no token.
zizmor:  ## Audit the GitHub Actions workflows and dependabot.yml with zizmor (needs Docker)
	@GH_TOKEN="$${GH_TOKEN:-$$(gh auth token 2>/dev/null)}"; export GH_TOKEN; \
	docker run --rm -v "$(CURDIR):/workspace:ro" -w /workspace $${GH_TOKEN:+-e GH_TOKEN} $(ZIZMOR_IMAGE) .

# The libraries the agent, the proxy, the Spring Boot starter, and the Ktor plugin ship, against GitHub's advisory
# database and the security advisories each library's own project has published, which the database, and so Dependabot,
# can lack. It fails when one applies, but for one of low or medium severity with no fixed version, which it only lists.
# The com.pambrose.advisories Gradle plugin does the work, through gh, which has to be logged in (or GH_TOKEN set).
advisories:  ## Check the shipped libraries against their projects' security advisories
	./gradlew advisories

# The "CodeScene Code Health Review" check, named for the pull request's base, comes from CodeScene's GitHub app, not a
# workflow: a delta analysis of the pull request against its base, with .codescene/code-health-rules.json. This runs
# that analysis with the local CodeScene CLI, cs (signed in with `cs auth login`), on what this checkout adds to its
# merge base with CODESCENE_BASE: its commits, its uncommitted changes, and its new files git doesn't track yet. cs
# skips a file the index doesn't have, so those are added to a throwaway copy of the index, never the real one. cs
# prints every finding, but the check's quality gates fail only on one that's new or worse (introduced or degraded)
# outside test code, so this fails on those alone, and lists them by file as the check does.
codescene:  ## Run CodeScene's pull request check locally with the cs CLI, on this checkout's changes since develop
	@command -v cs >/dev/null || { echo "Error: the CodeScene CLI, cs, isn't installed: https://codescene.io/docs/cli/index.html" >&2; exit 1; }; \
	command -v jq >/dev/null || { echo "Error: jq isn't installed" >&2; exit 1; }; \
	base=$$(git merge-base $(CODESCENE_BASE) HEAD) && index=$$(git rev-parse --git-path index) && tmp=$$(mktemp) || exit 1; \
	trap 'rm -f "$$tmp"' EXIT; cp "$$index" "$$tmp" || exit 1; export GIT_INDEX_FILE="$$tmp"; \
	git add --intent-to-add . || exit 1; \
	files=$$(git diff --name-only --diff-filter=d $$base | grep -v -E '$(CODESCENE_EXCLUDE)'); \
	if [ -z "$$files" ]; then echo "No changes outside test code since $(CODESCENE_BASE)"; exit 0; fi; \
	printf '%s\n' "$$files" | cs delta $$base --file-list - || exit 1; \
	json=$$(printf '%s\n' "$$files" | cs delta $$base --file-list - --output-format json --include-metadata) || exit 1; \
	worse=$$(printf '%s\n' "$$json" | jq -r '.results[]? | {name, worse: [.findings[] | select(."change-type" == "introduced" or ."change-type" == "degraded") | .category]} | select(.worse | length > 0) | "  \(.name): \(.worse | join(", "))"') || exit 1; \
	if [ -n "$$worse" ]; then \
		printf '\nThe CodeScene check would fail on these findings, new or worse outside test code:\n%s\n' "$$worse" >&2; exit 1; \
	fi; \
	echo "The CodeScene check would pass: no finding is new or worse outside test code"

container-tests:  ## Run the Testcontainers tests, building the fat JARs first (needs Docker)
	@DOCKER_HOST="$$(docker context inspect --format '{{.Endpoints.docker.Host}}' 2>/dev/null)"; \
	if [ -z "$$DOCKER_HOST" ]; then \
		echo "Error: could not detect active Docker context. Is Docker running?" >&2; exit 1; \
	fi; \
	echo "Using DOCKER_HOST=$$DOCKER_HOST"; \
	DOCKER_HOST="$$DOCKER_HOST" RUN_CONTAINER_TESTS=true $(GRADLE) test --tests "io.prometheus.containers.*"

all-tests: tests lincheck-tests container-tests tla-checks-full lean-checks ## Run the full suite: all tests, Lincheck, the container tests, the full TLA+ checks, and the Lean proofs

# container-tests.yml's helm-smoke job: installs the charts into a kind cluster with images built from this checkout, and
# scrapes through them. The cluster is this run's own, deleted when it ends, and kind writes its context to a kubeconfig
# that goes with it, so neither the charts nor the script can reach a cluster of the user's. It stops at a cluster of the
# same name, which another run may be using. The images are built as the Kubernetes demo builds its own: --load puts them
# in Docker's store whichever builder is selected, and without provenance the same jars give the same image.
helm-smoke:  ## Install the Helm charts into a kind cluster with this checkout's images, and scrape through them (needs Docker, kind, kubectl, and Helm)
	@for tool in docker kind kubectl helm curl; do \
		command -v $$tool >/dev/null || { echo "Error: $$tool isn't installed; make helm-smoke needs it" >&2; exit 1; }; \
	done; \
	docker info >/dev/null 2>&1 || { echo "Error: Docker isn't running" >&2; exit 1; }; \
	! kind get clusters 2>/dev/null | grep -qx '$(HELM_SMOKE_CLUSTER)' || { \
		echo "Error: a kind cluster named $(HELM_SMOKE_CLUSTER) exists. If no other run is using it, delete it with:" \
			"kind delete cluster --name $(HELM_SMOKE_CLUSTER)" >&2; exit 1; }
	$(GRADLE) agentJar proxyJar
	for component in proxy agent; do \
		docker buildx build --load --provenance=false -f etc/docker/$$component.Dockerfile \
			-t $(IMAGE_PREFIX)-$$component:$(HELM_SMOKE_TAG) . || exit 1; \
	done
	@dir=$$(mktemp -d) || exit 1; export KUBECONFIG="$$dir/config"; \
	trap 'kind delete cluster --name $(HELM_SMOKE_CLUSTER); rm -rf "$$dir"' EXIT; trap 'exit 130' INT TERM; \
	kind create cluster --name $(HELM_SMOKE_CLUSTER) --wait 2m \
		&& kind load docker-image $(IMAGE_PREFIX)-proxy:$(HELM_SMOKE_TAG) $(IMAGE_PREFIX)-agent:$(HELM_SMOKE_TAG) \
			--name $(HELM_SMOKE_CLUSTER) \
		&& IMAGE_TAG=$(HELM_SMOKE_TAG) scripts/helm-smoke-test.sh

# Runs CI's jobs one after another on the working tree, uncommitted changes included. The Codecov upload is left out, and
# so are the pull request's other workflows: `make pre-merge` adds container-tests.yml's jobs, and `make zizmor` runs
# zizmor.yml's.
ci:  ## Run the CI workflow's jobs locally: TLA+, alerting rules, Helm charts, the docs site, the Go agent, the consumer check, and the build (needs Docker and Go)
	$(call run_jobs,$(CI_JOBS),CI jobs)

pre-merge:  ## Run every CI job the owner's pull requests skip, for a change that needs them before its merge: make ci, the container tests, and the Helm smoke test (needs Docker, Go, Maven, kind, kubectl, and Helm)
	$(call run_jobs,$(PRE_MERGE_JOBS),pre-merge jobs)

# Every demo at once, on its own ports, as the demos' READMEs give them; together they take a lot of memory and CPU.
demos-up:  ## Start every demo with the latest release, one after another (needs Docker; the Kubernetes demo also needs kind, kubectl, and Helm)
	$(call run_demos,up)

demos-up-local:  ## The same, with every demo built from this checkout (needs a JDK 17 or later, and Maven for the Spring Boot demo, too)
	$(call run_demos,up-local)

demos-down:  ## Stop every demo: remove their containers and networks, and the Kubernetes demo's kind clusters
	$(call run_demos,down)

# Each demo's make screenshots, all at once (bin/screenshots-all.sh): it starts the demos built from this checkout one
# after another, as demos-up-local does, and takes each one's screenshots in the background as soon as it's up, each
# logging to build/screenshots/<demo>.log. make screenshots DEMOS="nginx ktor" takes some of them, given as an
# argument, since the DEMOS set here overrides one from the environment. It's for maintaining the site, as each
# demo's is, and needs what each demo's needs, so make help leaves it out. The script runs each demo's Makefile with
# the make that ran this one, exported, rather than passed as $(MAKE) in the recipe, which would make
# `make -n screenshots` take them.
screenshots: export MAKE := $(MAKE)
screenshots:
	@DEMOS="$(DEMOS)" ./bin/screenshots-all.sh

# One Gradle invocation, as in ci.yml: the code compiles once, and lint and detekt run alongside the compile; check, not
# build, since the fat JARs are container-tests', helm-smoke's, and image-scan's to build and test. --continue still
# runs the tests past a lint failure, and writes the coverage report when a coverage floor fails, but not when a test
# fails: the kover tasks depend on the test task, so Gradle skips them.
ci-build: js-check js-tests  ## The CI workflow's build job: the dashboard scripts' syntax and tests, compile, lint, detekt, the tests, and the coverage floors (MINI harness)
	HARNESS_CONFIG=MINI $(GRADLE) --continue clean check koverVerify koverVerifyPerClass koverXmlReport koverLog

# The dashboards' scripts are files (DASHBOARD_SCRIPTS_DIR), which nothing else parses until a browser loads them, and
# a syntax error in one stops the whole page's script. node --check reads each without running it. Without node it
# fails in CI (the CI variable is set there) rather than checking nothing, and skips elsewhere.
DASHBOARD_SCRIPTS_DIR := src/main/resources/io/prometheus/dashboard

js-check:  ## Check the syntax of the dashboards' scripts (src/main/resources/io/prometheus/dashboard/*.js) with node
	@if ! command -v node >/dev/null 2>&1; then \
		if [ -n "$$CI" ]; then echo "js-check: node is not installed" >&2; exit 1; fi; \
		echo "js-check: node is not installed, skipping"; exit 0; \
	fi; \
	set -- $(DASHBOARD_SCRIPTS_DIR)/*.js; \
	if [ ! -e "$$1" ]; then echo "js-check: no .js file in $(DASHBOARD_SCRIPTS_DIR)" >&2; exit 1; fi; \
	for f in "$$@"; do node --check "$$f" || exit 1; done; \
	echo "js-check: checked $$# script(s)"

# The dashboards' scripts run in jsdom, a browser's document in Node, by Node's own test runner (JS_TESTS_DIR), so a
# change to what a script does fails before a browser loads it, as a syntax error does in js-check. npm ci installs the
# lock file's packages afresh, running none of their install scripts. Without node and npm it fails in CI and skips
# elsewhere, as js-check does.
JS_TESTS_DIR := src/test/js

js-tests:  ## Run the dashboards' scripts in jsdom with node's test runner (src/test/js; installs its packages with npm)
	@if ! command -v node >/dev/null 2>&1 || ! command -v npm >/dev/null 2>&1; then \
		if [ -n "$$CI" ]; then echo "js-tests: node and npm are not installed" >&2; exit 1; fi; \
		echo "js-tests: node or npm is not installed, skipping"; exit 0; \
	fi; \
	cd $(JS_TESTS_DIR) && npm ci --ignore-scripts --no-audit --no-fund && npm test

# CI's consumer-check job. A Maven build that embeds the agent resolves the published POM by Maven's rules, which the
# repo's Gradle builds don't follow, so this publishes the artifact to the local Maven repository, needing no GPG key,
# as publish-local-snapshot does, and has etc/consumer-check/check.sh build a Maven project that embeds it.
consumer-check: _publish-consumer-check  ## Build a Maven project that embeds the agent against this checkout's POM, and check what it resolves (needs mvn)
	./etc/consumer-check/check.sh $(CONSUMER_CHECK_VERSION)

# Also in CI's consumer-check job: builds the Spring Boot demo's roastery against the same artifact, with the versions
# of the agent's libraries Spring Boot's dependency management sets, and runs RoasteryAgentTest, which starts the agent
# against a proxy and scrapes through it, so a Spring Boot release that breaks the agent at runtime fails here.
spring-boot-demo-check: _publish-consumer-check  ## Build and test the Spring Boot demo's roastery against this checkout's POM, at Spring Boot's versions (needs mvn)
	mvn --batch-mode --quiet -f $(SPRING_BOOT_DEMO_DIR)/app -Dprometheus-proxy.version=$(CONSUMER_CHECK_VERSION) verify

# The artifact both checks build against, published once however many of them a make run asks for.
_publish-consumer-check: _require-version
	$(GRADLE) -PoverrideVersion=$(CONSUMER_CHECK_VERSION) publishToMavenLocal

# Also in CI's consumer-check job: builds the Ktor demo's coffee shop (demos/ktor/app), a Gradle project of its
# own that embeds the agent through the Ktor plugin, against this checkout (a composite build, which lints it too), so
# a change to the plugin or to EmbeddedAgentConfig that breaks the demo fails here.
ktor-demo-check:  ## Build the Ktor demo's coffee shop against this checkout
	$(GRADLE) -p demos/ktor/app -PlocalProxy build

# Also in CI's consumer-check job: builds the plain Kotlin demo's oven (demos/plain-kotlin/app), a Gradle project of its
# own that embeds the agent in a plain Kotlin program, against this checkout (a composite build, which lints it too), so
# a change to EmbeddedAgentConfig, MetricsSource, or EmbeddedAgentInfo that breaks the demo fails here.
plain-kotlin-demo-check:  ## Build the plain Kotlin demo's oven against this checkout
	$(GRADLE) -p $(PLAIN_KOTLIN_DEMO_DIR)/app -PlocalProxy build

docker-clean-dry:  ## Preview what `make docker-clean` would reclaim (removes nothing)
	@./bin/docker-clean-tests.sh --dry-run --cache

docker-clean:  ## Reclaim Docker disk left by the container tests (ARGS="--all" to include cache, base and built images)
	@./bin/docker-clean-tests.sh $(ARGS)

scaling-tests:  ## Run the parameter-driven scaling container test (tune via SCALE_* vars; needs Docker)
	@$(SCALING_BANNER) scaling-tests "$(if $(SCALE_SETTINGS),$(SCALE_SETTINGS),built-in defaults)"
	@DOCKER_HOST="$$(docker context inspect --format '{{.Endpoints.docker.Host}}' 2>/dev/null)"; \
	if [ -z "$$DOCKER_HOST" ]; then \
		echo "Error: could not detect active Docker context. Is Docker running?" >&2; exit 1; \
	fi; \
	echo "Using DOCKER_HOST=$$DOCKER_HOST"; \
	DOCKER_HOST="$$DOCKER_HOST" RUN_CONTAINER_TESTS=true \
		$(foreach v,$(SCALE_VARS),$(if $($(v)),$(v)="$($(v))" )) \
		$(GRADLE) test --tests "io.prometheus.containers.ContainersScalingTest"

# Curated scaling presets. Each delegates to `scaling-tests` with a SCALE_* combo that hammers a
# different part of the system. They are dev/stress aids — NOT run by `all-tests` or CI (the default
# scaling table already runs via `container-tests`). Containers ≈ 2*agents + 2*consolidated + 1, so
# many-agents presets stress Docker/host while many-endpoints presets stress the proxy cheaply.

# Path/routing-table scaling: few agents, huge fan of paths. Stresses ProxyPathManager registration
# and routing (4 agents x 500 = 2000 paths) with only ~9 containers.
scaling-paths:  ## Scaling preset: 2000 paths across 4 agents (routing-table stress)
	@$(SCALING_BANNER) scaling-paths "2000 paths across 4 agents (routing-table stress)"
	@$(MAKE) --no-print-directory scaling-tests \
		SCALE_AGENTS=4 SCALE_ENDPOINTS_PER_AGENT=500 \
		SCALE_CONCURRENT=true SCALE_CONCURRENCY_LIMIT=100 TEST_MAX_HEAP_SIZE=2g

# Connection/stream scaling: many agents, few paths each. Stresses AgentContextManager, gRPC streams,
# heartbeats, and the transport filter (~81 containers — most likely to hit host/Docker limits first).
scaling-agents:  ## Scaling preset: 40 agents x 2 endpoints (gRPC connection stress)
	@$(SCALING_BANNER) scaling-agents "40 agents x 2 endpoints (gRPC connection stress)"
	@$(MAKE) --no-print-directory scaling-tests \
		SCALE_AGENTS=40 SCALE_ENDPOINTS_PER_AGENT=2 SCALE_CONCURRENT=false

# Chunking/gzip under load: big payloads through several agents at once. Stresses ChunkedContext
# reassembly, CRC validation, and gzip (16 paths x ~50k series; heap-heavy, few containers).
scaling-payload:  ## Scaling preset: 16 paths x 50k series (chunking/gzip stress)
	@$(SCALING_BANNER) scaling-payload "16 paths x 50k series (chunking/gzip stress)"
	@$(MAKE) --no-print-directory scaling-tests \
		SCALE_AGENTS=4 SCALE_ENDPOINTS_PER_AGENT=4 SCALE_SERIES_PER_ENDPOINT=50000 \
		SCALE_CONCURRENT=true TEST_MAX_HEAP_SIZE=4g

# Consolidated fan-out: one path served by many agents. Stresses response merging and agent selection
# on a single path (25 agents merge into one consolidated path; ~53 containers).
scaling-consolidated:  ## Scaling preset: 25-agent consolidated fan-out (response-merge stress)
	@$(SCALING_BANNER) scaling-consolidated "25-agent consolidated fan-out (response-merge stress)"
	@$(MAKE) --no-print-directory scaling-tests \
		SCALE_AGENTS=1 SCALE_ENDPOINTS_PER_AGENT=1 SCALE_CONSOLIDATED_AGENTS=25

# Scrape-correlation concurrency: high concurrent in-flight scrapes. Stresses ScrapeRequestManager
# request/response correlation and timeouts (1800 paths, 150 in flight at once; vary the limit).
scaling-concurrency:  ## Scaling preset: 1800 paths, 150 concurrent (scrape-correlation stress)
	@$(SCALING_BANNER) scaling-concurrency "1800 paths, 150 concurrent (scrape-correlation stress)"
	@$(MAKE) --no-print-directory scaling-tests \
		SCALE_AGENTS=6 SCALE_ENDPOINTS_PER_AGENT=300 \
		SCALE_CONCURRENT=true SCALE_CONCURRENCY_LIMIT=150 TEST_MAX_HEAP_SIZE=3g

# Broad soak: moderate on every axis at once — the most realistic mixed-load shape (501 paths,
# mixed payloads, fan-out, bounded concurrency; ~51 containers).
scaling-soak:  ## Scaling preset: every dimension at once (broad mixed-load soak)
	@$(SCALING_BANNER) scaling-soak "every dimension at once (broad mixed-load soak)"
	@$(MAKE) --no-print-directory scaling-tests \
		SCALE_AGENTS=20 SCALE_ENDPOINTS_PER_AGENT=25 SCALE_SERIES_PER_ENDPOINT=2000 \
		SCALE_CONSOLIDATED_AGENTS=5 SCALE_CONCURRENT=true \
		SCALE_CONCURRENCY_LIMIT=64 TEST_MAX_HEAP_SIZE=6g

all-scaling: scaling-paths scaling-agents scaling-payload scaling-consolidated scaling-concurrency scaling-soak  ## Run all scaling presets

regen-certs:  ## Regenerate the testing/certs TLS fixtures (CA + server + client, another CA's client, and older key forms; 100-year validity)
	@command -v openssl >/dev/null 2>&1 || { echo "Error: openssl not found on PATH" >&2; exit 1; }
	@echo "Regenerating TLS fixtures in testing/certs ..."
	@cd testing/certs && \
	openssl req -x509 -newkey rsa:2048 -nodes -keyout ca.key -out ca.pem -days 36500 \
		-subj "/C=AU/ST=Some-State/O=Internet Widgits Pty Ltd/CN=testca" && \
	openssl req -new -newkey rsa:2048 -nodes -keyout server1.key -out server1.csr \
		-subj "/C=US/ST=Illinois/L=Chicago/O=Example, Co./CN=*.test.google.com" && \
	printf 'subjectAltName=DNS:*.test.google.fr,DNS:waterzooi.test.google.be,DNS:*.test.youtube.com,IP:192.168.1.3\nbasicConstraints=CA:FALSE\n' > server1.ext && \
	openssl x509 -req -in server1.csr -CA ca.pem -CAkey ca.key -CAcreateserial -days 36500 \
		-extfile server1.ext -out server1.pem && \
	openssl req -new -newkey rsa:2048 -nodes -keyout client.key -out client.csr \
		-subj "/C=AU/ST=Some-State/O=Internet Widgits Pty Ltd/CN=testclient" && \
	printf 'basicConstraints=CA:FALSE\n' > client.ext && \
	openssl x509 -req -in client.csr -CA ca.pem -CAkey ca.key -CAcreateserial -days 36500 \
		-extfile client.ext -out client.pem && \
	openssl req -x509 -newkey rsa:2048 -nodes -keyout other-ca.key -out other-ca.pem -days 36500 \
		-subj "/C=AU/ST=Some-State/O=Internet Widgits Pty Ltd/CN=othertestca" && \
	openssl req -new -newkey rsa:2048 -nodes -keyout other-ca-client.key -out other-ca-client.csr \
		-subj "/C=AU/ST=Some-State/O=Internet Widgits Pty Ltd/CN=testclient" && \
	openssl x509 -req -in other-ca-client.csr -CA other-ca.pem -CAkey other-ca.key -CAcreateserial -days 36500 \
		-extfile client.ext -out other-ca-client.pem && \
	openssl verify -CAfile other-ca.pem other-ca-client.pem && \
	openssl rsa -in server1.key -traditional -out server1-pkcs1.key && \
	openssl ecparam -name prime256v1 -genkey -out ec-p256.key && \
	openssl ecparam -name secp384r1 -genkey -noout -out ec-p384.key && \
	for curve in p256 p384; do \
		openssl req -x509 -new -key ec-$$curve.key -out ec-$$curve.pem -days 36500 \
			-subj "/C=US/ST=Illinois/L=Chicago/O=Example, Co./CN=ec-$$curve" \
			-addext "subjectAltName=DNS:*.test.google.fr" || exit 1; \
	done && \
	rm -f ca.key ca.srl server1.csr server1.ext client.csr client.ext \
		other-ca.key other-ca.pem other-ca.srl other-ca-client.csr && \
	openssl verify -CAfile ca.pem server1.pem client.pem && \
	echo "Regenerated ca.pem, server1.pem, server1.key, server1-pkcs1.key, client.pem, client.key," \
		"other-ca-client.pem, other-ca-client.key, ec-p256.pem, ec-p256.key, ec-p384.pem, ec-p384.key in" \
		"testing/certs/"

coverage: coverage-html coverage-xml  ## Generate HTML and XML coverage reports

coverage-html:  ## Generate HTML coverage report
	$(GRADLE) koverHtmlReport

coverage-xml:  ## Generate XML coverage report
	$(GRADLE) koverXmlReport

coverage-log:  ## Print coverage % to console
	$(GRADLE) koverLog

coverage-verify:  ## Run kover coverage threshold verification (the total floors and the per-class floor)
	$(GRADLE) koverVerify koverVerifyPerClass

coverage-open: coverage-html  ## Open the HTML coverage report
	open build/reports/kover/html/index.html

coverage-packages: coverage-xml  ## Print per-package coverage from the XML report
	@python3 scripts/coverage_packages.py

coverage-clean:  ## Remove coverage reports and test outputs
	$(GRADLE) cleanTest
	rm -rf build/reports/kover build/kover

# Backwards-compatible alias for the previous `make reports` invocation.
reports: coverage  ## Alias for `coverage`

# The version the docs site advertises: the tag of every pambrose/prometheus-proxy and -agent image, and the version of
# the com.pambrose:prometheus-proxy coordinate, on its pages and in its snippets, which step 2 of docs/RELEASE.md bumps.
# Fails unless they give exactly one. It isn't the gradle.properties version (VERSION), which can be a -SNAPSHOT
# between releases, while the site still gives the last release. bin/docker-*.sh and the demos run its images. A tag
# ends at a letter or digit, so a sentence's full stop isn't part of it, and starts with a digit, so latest isn't a
# version.
site-version:  ## Print the version the docs site advertises in its image tags and Maven coordinate
	@versions=$$(grep -rhoE '(pambrose/prometheus-(proxy|agent)|com\.pambrose:$(MAVEN_ARTIFACTS_PATTERN)):[0-9]([0-9A-Za-z.-]*[0-9A-Za-z])?' \
		$(SITE_VERSION_SOURCES) | sed 's/.*://' | sort -u); \
	[ -n "$$versions" ] \
		|| { echo "ERROR: no image tag or Maven coordinate in $(SITE_VERSION_SOURCES) gives a version" >&2; exit 1; }; \
	[ "$$(echo "$$versions" | wc -l)" -eq 1 ] \
		|| { echo "ERROR: the docs site gives more than one version:" $$versions >&2; exit 1; }; \
	echo "$$versions"

# The only way the docs site deploys: a push to develop or master builds it without deploying (see docs.yml), so it
# changes with a release, which runs this once it has published and fast-forwarded master. gh runs the workflow on the
# default branch, master, the last release, so a run by hand deploys that release with any hotfix since.
gh-docs:  ## Build and deploy the docs site from master, the last release, now (runs the docs.yml workflow)
	gh workflow run docs.yml

gh-status:  ## Show recent docs.yml workflow runs
	gh run list --workflow=docs.yml

tsconfig:  ## Regenerate ConfigVals from config/config.conf via tscfg
	java -jar ./config/jars/tscfg-$(TSCFG_VERSION).jar --spec config/config.conf --pn io.prometheus.common --cn ConfigVals --dd src/main/java/io/prometheus/common

distro: build jars  ## Clean build + jars

# --load puts the images into the local Docker; a docker-container builder, like the one docker-push selects, otherwise
# keeps the result to itself. They're built for this machine's platform only, from the fat jars jars builds, as CI's
# image-scan job builds them.
docker-build: jars  ## Build the proxy and agent images for this machine's platform into the local Docker, tagged local
	docker buildx build --load -f ./etc/docker/proxy.Dockerfile -t prometheus-proxy:$(LOCAL_IMAGE_TAG) .
	docker buildx build --load -f ./etc/docker/agent.Dockerfile -t prometheus-agent:$(LOCAL_IMAGE_TAG) .

# Scans the images, not just their base: the libraries inside the fat jars are only visible here. Docker Scout lists
# every CVE it finds; CI's image-scan job runs Trivy instead, and fails only on a fixable HIGH or CRITICAL one.
docker-scan: docker-build  ## Build the proxy and agent images locally, then list their CVEs with Docker Scout
	docker scout cves prometheus-proxy:$(LOCAL_IMAGE_TAG)
	docker scout cves prometheus-agent:$(LOCAL_IMAGE_TAG)

# The multi-platform builds run in a builder of their own, buildx, which is created on the Docker VM's host network:
# on Docker Desktop, whose default bridge has an MTU of 65535, large uploads from a container on the bridge failed in
# tests where the same uploads from the host network passed. An existing buildx builder is used as it is, so
# `docker buildx rm buildx` has the next push create it this way.
docker-push: _require-version  ## Build and push multi-arch agent/proxy images
	@$(MAKE) --no-print-directory _check-release-commit
	@case "$(VERSION)" in \
		*SNAPSHOT*|*-rc*|*-beta*|*-alpha*) \
			echo "Refusing to push pre-release version $(VERSION) as :latest" >&2; exit 1;; \
	esac
	@$(MAKE) --no-print-directory jars
	# prepare multiarch
	docker buildx use buildx 2>/dev/null || docker buildx create --use --name=buildx --driver-opt network=host
	docker buildx build --platform $(PLATFORMS) $(IMAGE_LABELS) $(IMAGE_ATTESTATIONS) -f ./etc/docker/proxy.Dockerfile --push -t $(IMAGE_PREFIX)-proxy:latest -t $(IMAGE_PREFIX)-proxy:$(VERSION) .
	docker buildx build --platform $(PLATFORMS) $(IMAGE_LABELS) $(IMAGE_ATTESTATIONS) -f ./etc/docker/agent.Dockerfile --push -t $(IMAGE_PREFIX)-agent:latest -t $(IMAGE_PREFIX)-agent:$(VERSION) .

# Hashes the jars attached to the GitHub release rather than build/libs, since those are the files brew downloads, and
# checks them against the release's SHA256SUMS, once its SHA256SUMS.asc shows the release key signed it. Both formulae
# are made before either is written into the tap, so a missing or altered jar leaves the tap untouched.
homebrew-formulae: _require-version  ## Write the agent and proxy Homebrew formulae for the published release into HOMEBREW_TAP_DIR
	@[ -e "$(HOMEBREW_TAP_DIR)/.git" ] || { \
		echo "ERROR: $(HOMEBREW_TAP_DIR) is not a clone of pambrose/homebrew-tap; clone it there or set HOMEBREW_TAP_DIR" >&2; \
		exit 1; }
	@tmp="$$(mktemp -d)"; trap 'rm -rf "$$tmp"' EXIT; \
	base="https://github.com/pambrose/prometheus-proxy/releases/download/$(VERSION)"; \
	for file in $(addsuffix .jar,$(HOMEBREW_FORMULAE)) $(notdir $(RELEASE_SUMS) $(RELEASE_SUMS_SIGNATURE)); do \
		curl -fsSL -o "$$tmp/$$file" "$$base/$$file" \
			|| { echo "ERROR: could not download $$base/$$file; publish the $(VERSION) release first" >&2; exit 1; }; \
	done; \
	sums="$$tmp/$(notdir $(RELEASE_SUMS))"; \
	$(call release_signature_ok,"$$sums","$$tmp/$(notdir $(RELEASE_SUMS_SIGNATURE))") \
		|| { echo "ERROR: the release's $(notdir $(RELEASE_SUMS_SIGNATURE)) isn't the release key's signature" >&2; exit 1; }; \
	for name in $(HOMEBREW_FORMULAE); do \
		sha="$$(shasum -a 256 "$$tmp/$$name.jar" | cut -d' ' -f1)"; \
		[ "$$sha" = "$$(awk -v f="$$name.jar" '$$2 == f { print $$1 }' "$$sums")" ] \
			|| { echo "ERROR: the release's $$name.jar isn't the one its $(notdir $(RELEASE_SUMS)) gives" >&2; exit 1; }; \
		sed -e 's/@VERSION@/$(VERSION)/g' -e "s/@SHA256@/$$sha/g" "etc/homebrew/$$name.rb" > "$$tmp/$$name.rb"; \
	done; \
	mkdir -p "$(HOMEBREW_TAP_DIR)/Formula"; \
	for name in $(HOMEBREW_FORMULAE); do \
		cp "$$tmp/$$name.rb" "$(HOMEBREW_TAP_DIR)/Formula/" && echo "Wrote $(HOMEBREW_TAP_DIR)/Formula/$$name.rb for $(VERSION)"; \
	done

# What docker-verify reads of an image, in one inspection: its platforms, the platforms it has an SBOM and provenance
# for, each as <part>:<platform> between spaces, and its digest, last.
IMAGE_INSPECTION := {{range .Manifest.Manifests}}image:{{.Platform.OS}}/{{.Platform.Architecture}}{{with \
	.Platform.Variant}}/{{.}}{{end}} {{end}}{{range $$p, $$s := .SBOM}}SBOM:{{$$p}} {{end}}{{range $$p, $$s := \
	.Provenance}}provenance:{{$$p}} {{end}} digest:{{.Manifest.Digest}}

docker-verify: _require-version  ## Check both published VERSION images carry every platform in PLATFORMS, with an SBOM and provenance, and latest matches
	@for c in proxy agent; do \
		image=$(IMAGE_PREFIX)-$$c; \
		out=" $$(docker buildx imagetools inspect $$image:$(VERSION) --format '$(IMAGE_INSPECTION)')" || exit 1; \
		for platform in $$(echo $(PLATFORMS) | tr ',' ' '); do \
			for part in image SBOM provenance; do \
				case "$$out" in *" $$part:$$platform "*) ;; \
					*) echo "ERROR: $$image:$(VERSION) has no $$part for $$platform" >&2; exit 1;; esac; \
			done; \
		done; \
		[ "$$(docker buildx imagetools inspect $$image:latest --format '{{.Manifest.Digest}}')" = "$${out##* digest:}" ] \
			|| { echo "ERROR: $$image:latest is not $$image:$(VERSION)" >&2; exit 1; }; \
		echo "$$image:$(VERSION) (and :latest) published for $(PLATFORMS), with an SBOM and provenance"; \
	done

# Publishes nothing: it fails unless this checkout is fit to publish VERSION. The local checks run first, then the
# network ones (GitHub's CI checks for HEAD, Maven Central, Docker Hub). Both changelogs must date VERSION's section the
# day it runs (_check-changelogs), and every file step 2 bumps must name VERSION and no longer the previous release
# where step 2 bumps it (_check-version-files). Every CI check passing isn't enough, since with [skip ci] or a disabled
# workflow a lone third-party check can be the whole list: each RELEASE_REQUIRED_JOBS job must also have run for HEAD
# and passed. And every demo's NEEDS_RELEASE_AFTER must be below VERSION (_check-demos-pull-release). Docker and elan
# are checked here, before the tests, since all-tests needs both and would otherwise fail only after its longest runs.
# Once every check has passed, it writes the commit to RELEASE_COMMIT_FILE, for _check-release-commit: HEAD as it was
# when the recipe began, since make expands a recipe whole before it runs any of it, so a commit checked out meanwhile
# isn't taken for the one checked.
release-check: _require-version _check-gpg-env _check-maven-central-env _check-demos-pull-release  ## Fail unless this checkout is fit to publish VERSION
	@case "$(VERSION)" in *SNAPSHOT*|*-rc*|*-beta*|*-alpha*) \
		echo "ERROR: $(VERSION) is a pre-release; make release publishes final versions" >&2; exit 1;; esac
	@$(MAKE) --no-print-directory _check-release-checkout
	@git merge-base --is-ancestor origin/$(RELEASED_BRANCH) HEAD \
		|| { echo "ERROR: origin/$(RELEASED_BRANCH) has commits HEAD lacks, so it can't fast-forward to the release;" \
			"merge it into $(RELEASE_BRANCH) first" >&2; exit 1; }
	@$(MAKE) --no-print-directory _check-changelogs _check-version-files
	@$(MAKE) --no-print-directory _check-release-tag TAG='$(VERSION)'
	@docker info >/dev/null 2>&1 \
		|| { echo "ERROR: Docker isn't running; the container tests and docker-push need it" >&2; exit 1; }
	@test -n "$(LAKE)" \
		|| { echo "ERROR: lake isn't installed; all-tests runs make lean-checks, which needs elan" >&2; exit 1; }
	@runs=$$(gh api "repos/{owner}/{repo}/commits/$$(git rev-parse HEAD)/check-runs" --paginate \
		--jq '.check_runs[] | "\(.status) \(.conclusion) \(.name)"') \
		|| { echo "ERROR: could not read HEAD's CI checks from GitHub; is gh logged in?" >&2; exit 1; }; \
	[ -n "$$runs" ] || { echo "ERROR: no CI checks have run for HEAD" >&2; exit 1; }; \
	failed=$$(echo "$$runs" | grep -Ev '^completed (success|skipped|neutral) ' | sed 's/^/  /'); \
	[ -z "$$failed" ] || { printf 'ERROR: CI has not passed for HEAD:\n%s\n' "$$failed" >&2; exit 1; }
	@$(MAKE) --no-print-directory _check-ci-jobs REQUIRED_JOBS='$(RELEASE_REQUIRED_JOBS)'
	@$(MAKE) --no-print-directory _check-rust-crate
	@$(MAKE) --no-print-directory _check-go-agent
	@for a in $(MAVEN_ARTIFACTS); do \
		! curl -fsI "$(MAVEN_CENTRAL_URL)/$$a/$(VERSION)/$$a-$(VERSION).pom" >/dev/null 2>&1 \
			|| { echo "ERROR: com.pambrose:$$a:$(VERSION) is already on Maven Central; bump the version" >&2; exit 1; }; \
	done
	@for c in proxy agent; do \
		! docker buildx imagetools inspect $(IMAGE_PREFIX)-$$c:$(VERSION) >/dev/null 2>&1 \
			|| { echo "ERROR: $(IMAGE_PREFIX)-$$c:$(VERSION) is already published; bump the version" >&2; exit 1; }; \
	done
	@echo '$(shell git rev-parse HEAD)' > "$(RELEASE_COMMIT_FILE)"
	@echo "Ready to release $(VERSION) from $$(git rev-parse --short "$$(cat "$(RELEASE_COMMIT_FILE)")")"

# The commit release-check last passed in this checkout, which it keeps in git's directory: a worktree has its own. Give
# RELEASE_COMMIT on make's command line to finish a release from another clone, whose release-check would refuse a
# version that's partly published.
RELEASE_COMMIT_FILE = $$(git rev-parse --git-path release-commit)
RELEASE_COMMIT ?= $(shell cat "$(RELEASE_COMMIT_FILE)" 2>/dev/null)

# Fails unless HEAD is RELEASE_COMMIT, with nothing changed. Every target that publishes from the checkout runs it,
# since a branch can be switched, or a file edited, after release-check: while the tests run, or before a release that
# stopped is finished. Each runs it as its recipe's first line, never as a prerequisite, which make runs once for all
# the targets it's given, so those after the first wouldn't look again. It looks only as a target starts: what changes
# after that, while gpg asks for the passphrase or an image builds, stops the next target, not that one. release-promote
# and gh-docs don't need it: they go by the tag and by master.
_check-release-commit:
	@head=$$(git rev-parse HEAD) && changes=$$(git status --porcelain) || exit 1; \
	commit='$(RELEASE_COMMIT)'; \
	[ -n "$$commit" ] || { printf '%s\n' \
		"ERROR: make release-check hasn't passed in this checkout, so nothing can be published from it." \
		"Start with make release, which runs it. To finish a release that another clone began, check out its commit," \
		"and add RELEASE_COMMIT=<commit> to this command." >&2; exit 1; }; \
	case "$$head" in "$$commit"*) ;; *) printf '%s\n' \
		"ERROR: make release-check passed $$commit, but $$head is checked out." \
		"If nothing of that release is published yet, start again with make release, which checks what's checked out." \
		"If some of it is, finish it from the commit that passed:" \
		"git switch --detach $$commit, then this target and those after it." >&2; exit 1;; \
	esac; \
	[ -z "$$changes" ] || { printf '%s\n' \
		"ERROR: the working tree isn't clean, as it was when make release-check passed $$commit:" "$$changes" \
		"Undo the changes, or move them out of the checkout. Then, if nothing of the release is published yet, start" \
		"again with make release, and if some of it is, go on with this target and those after it." >&2; exit 1; }

# Fails unless the checkout is a clean RELEASE_BRANCH that is what origin has.
_check-release-checkout:
	@test -z "$$(git status --porcelain)" \
		|| { echo "ERROR: the working tree is dirty; commit or stash first" >&2; exit 1; }
	@branch=$$(git rev-parse --abbrev-ref HEAD); [ "$$branch" = "$(RELEASE_BRANCH)" ] \
		|| { echo "ERROR: releases are cut from $(RELEASE_BRANCH), not $$branch" >&2; exit 1; }
	@git fetch -q origin $(sort $(RELEASE_BRANCH) $(RELEASED_BRANCH)) \
		&& [ "$$(git rev-parse HEAD)" = "$$(git rev-parse origin/$(RELEASE_BRANCH))" ] \
		|| { echo "ERROR: HEAD is not origin/$(RELEASE_BRANCH); pull or push first" >&2; exit 1; }

# Fails when TAG is on another commit than HEAD. One on HEAD is that of a release that stopped partway.
_check-release-tag:
	@tagged=$$(git rev-parse -q --verify "refs/tags/$(TAG)^{commit}"); \
	[ -z "$$tagged" ] || [ "$$tagged" = "$$(git rev-parse HEAD)" ] \
		|| { echo "ERROR: tag $(TAG) points at another commit" >&2; exit 1; }

# Fails unless make rust-release has published the version of the Rust agent that its Cargo.toml gives, which the docs a
# release deploys have users add: crates.io's index has the version, not yanked, and origin has its tag, the last thing
# rust-release does. Without the tag, the crate there could be another's, as its name is anyone's until it's published.
# The tag's agent also has to be this checkout's, which the docs and the release notes describe: its sources but the
# tests, and its Cargo.toml up to the dev dependencies, past which nothing changes what a user gets.
_check-rust-crate:
	@version=$$(awk -F'"' '/^version = / { print $$2; exit }' $(RUST_DIR)/Cargo.toml); \
	curl -fsS $(CRATES_INDEX_URL)/pr/om/$(RUST_CRATE) | grep -F "\"vers\":\"$$version\"" | grep -qF '"yanked":false' \
		|| { echo "ERROR: crates.io doesn't give $(RUST_CRATE) $$version, which the docs have users add; publish it first" \
			"with make rust-release RUST_VERSION=v$$version" >&2; exit 1; }; \
	git fetch -q --no-tags origin "refs/tags/rust/v$$version" \
		|| { echo "ERROR: crates.io has $(RUST_CRATE) $$version, but origin has no tag rust/v$$version, which make" \
			"rust-release pushes; check that the crate is ours, then tag the commit it was published from" >&2; exit 1; }; \
	manifest() { git show "$$1:$(RUST_DIR)/Cargo.toml" | sed '/^\[dev-dependencies\]/,$$d'; }; \
	git diff --quiet FETCH_HEAD HEAD -- $(RUST_DIR)/src ':!$(RUST_DIR)/src/tests' \
		&& [ "$$(manifest FETCH_HEAD)" = "$$(manifest HEAD)" ] \
		|| { echo "ERROR: the Rust agent has changed since rust/v$$version, which the docs have users add; give it a new" \
			"version (docs/RELEASE.md's The Rust Agent), and publish that first. The changes:" >&2; \
			git log --format='  %h %s' FETCH_HEAD..HEAD -- $(RUST_DIR)/src $(RUST_DIR)/Cargo.toml >&2; exit 1; }

# Fails unless make go-release has published the Go agent as it is in this checkout, which the docs and the release notes
# describe: its last version, the newest tag HEAD has, is on origin, where go get finds it, and what a program gets of
# the module hasn't changed since. The module gives its version nowhere but in the tag. A tag HEAD doesn't have is of
# work a hotfix, released from master, doesn't have either.
_check-go-agent:
	@$(MAKE) --no-print-directory _fetch-agent-tags AGENT=go
	@tag=$$(git tag --list 'go/v*' --merged HEAD --sort=-version:refname | head -1); \
	[ -n "$$tag" ] \
		|| { echo "ERROR: the Go agent has no version, and the docs have users add it; publish one first with" \
			"make go-release GO_VERSION=v0.1.0" >&2; exit 1; }; \
	git ls-remote --exit-code origin "refs/tags/$$tag" >/dev/null \
		|| { echo "ERROR: origin has no tag $$tag, which this checkout has and make go-release pushes; run that again" \
			"with GO_VERSION=$${tag#go/}" >&2; exit 1; }; \
	git diff --quiet "$$tag" HEAD -- $(GO_AGENT_FILES) \
		|| { echo "ERROR: the Go agent has changed since $$tag, the version go get gives users; publish it as a new" \
			"version first (docs/RELEASE.md's The Go Agent). The changes:" >&2; \
			git log --format='  %h %s' "$$tag"..HEAD -- $(GO_AGENT_FILES) >&2; exit 1; }

# Fetches origin's tags of the go or rust AGENT.
_fetch-agent-tags:
	@git fetch -q origin 'refs/tags/$(AGENT)/v*:refs/tags/$(AGENT)/v*' \
		|| { echo "ERROR: could not fetch the $(AGENT) agent's tags from origin" >&2; exit 1; }

# Fails unless each of REQUIRED_JOBS, a list as RELEASE_REQUIRED_JOBS is, has run for HEAD and passed.
_check-ci-jobs:
	@wfruns=$$(gh api "repos/{owner}/{repo}/actions/runs?head_sha=$$(git rev-parse HEAD)&per_page=100" \
		--jq '.workflow_runs[] | "\(.id) \(.path | sub(".*/"; ""))"') \
		|| { echo "ERROR: could not read HEAD's workflow runs from GitHub; is gh logged in?" >&2; exit 1; }; \
	jobs=$$(echo "$$wfruns" | while read -r id wf; do \
			[ -n "$$id" ] || continue; \
			gh api "repos/{owner}/{repo}/actions/runs/$$id/jobs?per_page=100" \
				--jq ".jobs[] | \"$$wf/\(.name) \(.conclusion)\"" || exit 1; \
		done) \
		|| { echo "ERROR: could not read the jobs of HEAD's workflow runs from GitHub" >&2; exit 1; }; \
	missing=$$(echo '$(REQUIRED_JOBS)' | tr ';' '\n' | sed 's/^ *//' | while read -r job; do \
		echo "$$jobs" | grep -qFx "$$job success" || echo "  $$job"; done); \
	[ -z "$$missing" ] || { printf 'ERROR: required CI jobs have not passed for HEAD:\n%s\n' "$$missing" >&2; exit 1; }

# A recipe line that stops a release unless its user answers y.
ask_to_continue = @printf 'Continue? [y/N] ' && read ans && [ "$$ans" = "y" ] || { echo "Nothing published."; exit 1; }

_confirm-release:
	@$(MAKE) --no-print-directory _check-release-commit
	@echo "About to publish $(VERSION) from commit $$(git rev-parse HEAD)."
	@echo "A Maven Central release can't be removed."
	@label="  Maven Central:"; for a in $(MAVEN_ARTIFACTS); do \
		printf '%-16s com.pambrose:%s:%s\n' "$$label" "$$a" "$(VERSION)"; label=""; \
	done
	@echo "  Docker Hub:    $(IMAGE_PREFIX)-proxy and $(IMAGE_PREFIX)-agent, tagged $(VERSION) and latest"
	@echo "                 for $(PLATFORMS)"
	$(ask_to_continue)

# Each step runs only if the one before it passed, so nothing is published until the checkout passes release-check, the
# check of the shipped libraries' security advisories, the full test suite (whose container tests build the images and
# scrape through them), and the release build. Steps 4-8 of docs/RELEASE.md. Step 8 ends by pushing the release tag,
# which the docs' `git clone --branch VERSION` commands check out, then creating the GitHub release on it (step 7), with
# the JARs the Quick Start downloads, then fast-forwarding master to the release (release-promote), and then gh-docs: a
# push doesn't deploy the docs site, so the site shows the previous release until this deploys the new one from master,
# by which time its clone commands' tag and its download links' release exist. Everything is published by then, so a
# failure to start that deploy is reported without hiding the next step. gh's own lines on how to see the run it started
# are dropped, since the summary names make gh-status. The Homebrew tap (step 9) and the skill's evals (step 10), the
# steps left, are printed as the next steps, with the GitHub release's link: its notes are RELEASE_NOTES.md's section,
# merged before the release, so there's nothing to proofread. After a partial release, finish with the remaining
# targets, from the same commit: release-check refuses a version already published, and the targets any other commit.
release:  ## Gate, test, build, publish VERSION to Maven Central, Docker Hub, and GitHub (asks first), deploy the docs
	$(MAKE) release-check
	$(MAKE) advisories
	$(MAKE) all-tests
	$(MAKE) distro
	@$(MAKE) --no-print-directory _confirm-release
	$(MAKE) publish-maven-central
	$(MAKE) docker-push
	$(MAKE) docker-verify
	$(MAKE) release-tag
	$(MAKE) github-release
	$(MAKE) release-promote
	@if $(MAKE) --no-print-directory gh-docs >/dev/null; then \
		docs="Started the docs site deploy; make gh-status shows the run."; \
	else \
		docs="WARNING: could not start the docs site deploy; run make gh-docs."; \
	fi; \
	echo; \
	echo "Published $(VERSION) to Maven Central, Docker Hub, and GitHub. $$docs"; \
	echo "The GitHub release: https://github.com/pambrose/prometheus-proxy/releases/tag/$(VERSION)"; \
	echo "Next (step 9 of docs/RELEASE.md): make homebrew-formulae, then commit and push the tap"; \
	echo "Then (step 10): make llm-evals and make llm-evals-check, and add the pass to docs/llm-evals.md's Results"

# The JARs the GitHub release carries, which distro builds: the fat JARs, which the Quick Start's JAR tab downloads and
# make homebrew-formulae hashes, and the sources JAR.
GITHUB_RELEASE_ASSETS = build/libs/prometheus-agent.jar build/libs/prometheus-proxy.jar \
	build/libs/prometheus-proxy-$(VERSION)-sources.jar

# What the GitHub release carries beside the JARs, which the security guide's Verifying a Release section checks
# (December 4 audit, #8): IMAGE_DIGESTS names each published VERSION image by its digest, as docker pull takes it;
# SHA256SUMS gives the SHA-256 of the JARs and IMAGE_DIGESTS, as sha256sum --check reads it; and SHA256SUMS.asc is the
# release key's signature of it.
RELEASE_IMAGES := build/libs/IMAGE_DIGESTS
RELEASE_SUMS := build/libs/SHA256SUMS
RELEASE_SUMS_SIGNATURE := $(RELEASE_SUMS).asc

# The notes github-release gives the GitHub release, written beside the JARs.
GITHUB_RELEASE_NOTES := build/github-release-notes.md

# Writes IMAGE_DIGESTS for the images docker-push published, and SHA256SUMS for it and the JARs, and signs it.
# github-release runs it, after docker-verify, so the digests are the images' that release checked. It builds the JARs
# again first, which does nothing when they're this commit's, since a release finished later can find another's there.
release-sums: _require-version _check-gpg-env  ## Write and sign SHA256SUMS for VERSION's JARs and images (github-release runs it)
	@$(MAKE) --no-print-directory _check-release-commit
	$(GRADLE) :agentJar :proxyJar :sourcesJar
	@for f in $(GITHUB_RELEASE_ASSETS); do \
		[ -f "$$f" ] || { echo "ERROR: $$f is missing; make distro builds it" >&2; exit 1; }; \
	done
	@for c in proxy agent; do \
		image=$(IMAGE_PREFIX)-$$c:$(VERSION); \
		digest=$$(docker buildx imagetools inspect "$$image" --format '{{.Manifest.Digest}}' 2>/dev/null) \
			|| { echo "ERROR: $$image isn't on Docker Hub; make docker-push publishes it" >&2; exit 1; }; \
		echo "$$image@$$digest"; \
	done > $(RELEASE_IMAGES).tmp && mv $(RELEASE_IMAGES).tmp $(RELEASE_IMAGES)
	@(cd $(dir $(RELEASE_SUMS)) && shasum -a 256 $(notdir $(GITHUB_RELEASE_ASSETS) $(RELEASE_IMAGES))) > $(RELEASE_SUMS).tmp \
		&& mv $(RELEASE_SUMS).tmp $(RELEASE_SUMS)
	@gpg --local-user $(RELEASE_KEY_FINGERPRINT) --armor --detach-sign --yes --output $(RELEASE_SUMS_SIGNATURE) \
		$(RELEASE_SUMS)
	@echo "Wrote $(RELEASE_IMAGES) and $(RELEASE_SUMS), signed in $(RELEASE_SUMS_SIGNATURE)"

# Step 7 of docs/RELEASE.md: VERSION's GitHub release, on the tag release-tag pushed, titled vVERSION, with
# github-release-notes' notes, the JARs, and release-sums' IMAGE_DIGESTS, SHA256SUMS, and its signature. make release
# runs it before gh-docs, so the deployed Quick Start's download links work from the start. The notes are written on a
# line of their own, since make -n runs a line that names $(MAKE), and a dry run mustn't reach gh.
#
# Releases are immutable once published, so a run that finds one there can't change it. This creates the release as a
# draft with no files, uploads them to it one at a time, and publishes it once the draft has them all, so a run that a
# dropped connection stops leaves a draft, which running it again finishes. A file counts as uploaded once the draft has
# it, the same as this checkout's, whatever gh said: gh retries an upload whose reply was lost, and the retry fails as a
# duplicate of the file it sent. So a file the draft has isn't uploaded again, and one it lacks gets three tries a run.
# gh release create given the files, which this once ran, deleted the draft when one upload failed. A published
# release, one this run published too, is then checked: every file but the signature, which signing again changes, must
# be there and the same as this checkout's, and its signature must be the release key's of SHA256SUMS.
github-release: _require-version release-sums  ## Create VERSION's GitHub release, with its notes, JARs, and signed SHA256SUMS (make release runs it)
	@mkdir -p $(dir $(GITHUB_RELEASE_NOTES)) && $(MAKE) -s --no-print-directory github-release-notes >$(GITHUB_RELEASE_NOTES)
	@files="$(GITHUB_RELEASE_ASSETS) $(RELEASE_IMAGES) $(RELEASE_SUMS)"; \
	uploaded() { gh release view '$(VERSION)' --json assets \
		--jq '.assets[] | select(.state == "uploaded") | "\(.name) \(.digest)"'; }; \
	state=$$(gh release view '$(VERSION)' --json isDraft --jq 'if .isDraft then "draft" else "published" end' 2>&1) \
		|| case "$$state" in \
			*"release not found"*) state=none ;; \
			*) echo "ERROR: could not read the GitHub release $(VERSION): $$state" >&2; exit 1 ;; \
		esac; \
	done_message="The GitHub release $(VERSION) was published already, with these files"; \
	if [ "$$state" = none ]; then \
		gh release create '$(VERSION)' --verify-tag --draft --title 'v$(VERSION)' --notes-file $(GITHUB_RELEASE_NOTES) \
			>/dev/null || exit 1; \
		state=draft; \
	fi; \
	if [ "$$state" = draft ]; then \
		for f in $$files $(RELEASE_SUMS_SIGNATURE); do \
			name=$$(basename "$$f"); want="$$name sha256:$$(shasum -a 256 "$$f" | cut -d' ' -f1)"; try=0; \
			until uploaded | grep -qxF "$$want"; do \
				try=$$((try + 1)); \
				[ $$try -le 3 ] || { echo "ERROR: could not upload $$name to the GitHub release $(VERSION)," \
					"a draft until all its files are there; run make github-release again" >&2; exit 1; }; \
				gh release upload '$(VERSION)' --clobber "$$f" >/dev/null \
					|| echo "Uploading $$name failed or wasn't confirmed (try $$try of 3); checking the draft" >&2; \
			done; \
		done; \
		gh release edit '$(VERSION)' --draft=false --notes-file $(GITHUB_RELEASE_NOTES) >/dev/null || exit 1; \
		done_message="Published the GitHub release $(VERSION) with its files"; \
	fi; \
	published=$$(uploaded) || exit 1; \
	for f in $$files; do \
		name=$$(basename "$$f"); \
		digest=$$(echo "$$published" | awk -v n="$$name" '$$1 == n { print $$2 }'); \
		[ -n "$$digest" ] \
			|| { echo "ERROR: the published GitHub release $(VERSION) has no $$name, and can't be given one" >&2; exit 1; }; \
		[ "$$digest" = "sha256:$$(shasum -a 256 "$$f" | cut -d' ' -f1)" ] \
			|| { echo "ERROR: the published GitHub release $(VERSION) has another $$name than $$f" >&2; exit 1; }; \
	done; \
	tmp=$$(mktemp -d); trap 'rm -rf "$$tmp"' EXIT; \
	{ gh release download '$(VERSION)' --pattern '$(notdir $(RELEASE_SUMS_SIGNATURE))' --dir "$$tmp" \
		&& $(call release_signature_ok,$(RELEASE_SUMS),"$$tmp/$(notdir $(RELEASE_SUMS_SIGNATURE))"); } \
		|| { echo "ERROR: the published GitHub release $(VERSION) has no release key's signature of $(RELEASE_SUMS)" >&2; exit 1; }; \
	echo "$$done_message"

# The notes github-release gives VERSION's GitHub release: RELEASE_NOTES.md's section for VERSION, without its
# _Released_ line and with its headings a level up, then the full changelog's link, from the release section below
# VERSION's in CHANGELOG.md. GitHub shows a release's line breaks as written, so each paragraph and list item goes on
# one line; a fenced block stays as it is.
github-release-notes: _require-version  ## Print the notes github-release gives VERSION's GitHub release
	@prev=$$(awk -v h='## [$(VERSION)]' 'f && /^## \[/ { sub(/^## \[/, ""); sub(/\].*/, ""); print; exit } index($$0, h) == 1 { f = 1 }' CHANGELOG.md); \
	[ -n "$$prev" ] || { echo "ERROR: CHANGELOG.md has no release section below [$(VERSION)]" >&2; exit 1; }; \
	awk -v h='## $(VERSION)' ' \
		function out(s) { if (gap && shown) print ""; gap = 0; print s; shown = 1 } \
		function flush() { if (buf != "") out(buf); buf = "" } \
		!f { f = ($$0 == h); next } \
		/^## / || /^---$$/ { exit } \
		fence { print; if ($$0 ~ /^ *```/) fence = 0; next } \
		/^ *```/ { flush(); out($$0); fence = 1; next } \
		!shown && buf == "" && /^_Released .*_$$/ { next } \
		NF == 0 { flush(); gap = 1; next } \
		/^#/ { flush(); sub(/^#/, ""); out($$0); next } \
		/^ *([-*+]|[0-9]+\.) / { flush(); buf = $$0; next } \
		{ line = $$0; sub(/^ +/, "", line); buf = (buf == "" ? line : (buf " " line)) } \
		END { flush(); exit !(f && shown) }' RELEASE_NOTES.md \
		|| { echo "ERROR: RELEASE_NOTES.md has no '## $(VERSION)' section to give the GitHub release" >&2; exit 1; }; \
	echo; \
	echo "**Full Changelog**: https://github.com/pambrose/prometheus-proxy/compare/$$prev...$(VERSION)"

# Tags HEAD as VERSION, as the earlier releases' lightweight tags are, and pushes the tag. make release runs it once
# everything is published, before it creates the GitHub release on it and deploys the docs site, whose
# `git clone --branch VERSION` commands need the tag. A tag already on HEAD, from a release that stopped partway, is
# pushed again; one on another commit fails, as release-check does.
release-tag: _require-version  ## Tag HEAD as VERSION and push the tag (make release runs it before deploying the docs)
	@$(MAKE) --no-print-directory _check-release-commit
	@$(MAKE) --no-print-directory _tag-head TAG='$(VERSION)'

# Tags HEAD as TAG, unless it has the tag already, and pushes the tag.
_tag-head: _check-release-tag
	@git rev-parse -q --verify "refs/tags/$(TAG)" >/dev/null || git tag "$(TAG)"
	@git push --quiet origin "refs/tags/$(TAG)" \
		&& echo "Tagged $$(git rev-parse --short HEAD) as $(TAG) and pushed the tag"

# The Go agent's release, apart from the proxy's (docs/RELEASE.md's The Go Agent). A tag, go/v<version>, is all it
# takes, and once it's pushed the version can't be changed or taken back. Like release-check, this publishes nothing: it
# fails unless the checkout is what origin's RELEASE_BRANCH has, and CI's go job passed for that commit. From v2 on, a
# version needs a module path that ends in it, so this takes only v0 and v1. It never asks Go's module proxy for the
# version, which remembers one it couldn't find for up to 30 minutes.
go-release-check: _go  ## Fail unless this checkout is fit to publish the Go agent as GO_VERSION
	@echo '$(GO_VERSION)' | grep -Eqx 'v[01]\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)' \
		|| { echo "ERROR: GO_VERSION must be a version such as v0.1.0, not '$(GO_VERSION)'" >&2; exit 1; }
	@$(MAKE) --no-print-directory _check-agent-release AGENT=go AGENT_VERSION='$(GO_VERSION)'
	@echo "Ready to release the Go agent $(GO_VERSION) from $$(git rev-parse --short HEAD)"

# Fails unless the go or rust AGENT can be released from this checkout as AGENT_VERSION: the checkout is what origin's
# RELEASE_BRANCH has, no other commit has the version's tag, here or on origin, and CI's job for the agent, which runs
# its checks and its conformance suite, passed for the commit.
_check-agent-release: _check-release-checkout _fetch-agent-tags
	@$(MAKE) --no-print-directory _check-release-tag TAG='$(AGENT)/$(AGENT_VERSION)'
	@$(MAKE) --no-print-directory _check-ci-jobs REQUIRED_JOBS='ci.yml/$(AGENT)'

# In a recipe, the last release of the go or rust agent: $(call last_agent_tag,<agent>)
last_agent_tag = $$(git tag --list '$(1)/v*' --sort=-version:refname | grep -m1 . || echo none)

_confirm-go-release:
	@echo "About to publish $(GO_MODULE) $(GO_VERSION) (the last tag: $(call last_agent_tag,go))." \
		"A Go version can't be removed."
	$(ask_to_continue)

# The last step has Go's module proxy fetch the version, so go get finds it and pkg.go.dev lists it.
go-release:  ## Check and publish the Go agent as GO_VERSION, by pushing its go/v<version> tag (asks first)
	$(MAKE) go-release-check
	@$(MAKE) --no-print-directory _confirm-go-release
	$(MAKE) _tag-head TAG='go/$(GO_VERSION)'
	@GOPROXY=https://proxy.golang.org go list -m $(GO_MODULE)@$(GO_VERSION) \
		|| { echo "ERROR: the tag is pushed, but Go's module proxy didn't give the version; ask it again with" >&2; \
			echo "  GOPROXY=https://proxy.golang.org go list -m $(GO_MODULE)@$(GO_VERSION)" >&2; exit 1; }
	@echo "Published the Go agent $(GO_VERSION): https://pkg.go.dev/$(GO_MODULE)/agent@$(GO_VERSION)"

# The Rust agent's release, apart from the proxy's (docs/RELEASE.md's The Rust Agent), to crates.io, where a version can
# be yanked, but not changed or published again. Like go-release-check, this publishes nothing. The crate gives its
# version itself, so RUST_VERSION has to agree with it, and cargo builds the crate from what its package would hold.
rust-release-check: _rust  ## Fail unless this checkout is fit to publish the Rust agent as RUST_VERSION
	@echo '$(RUST_VERSION)' | grep -Eqx 'v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)' \
		|| { echo "ERROR: RUST_VERSION must be a version such as v0.1.0, not '$(RUST_VERSION)'" >&2; exit 1; }
	@grep -qFx 'version = "$(RUST_VERSION:v%=%)"' $(RUST_DIR)/Cargo.toml \
		|| { echo "ERROR: $(RUST_DIR)/Cargo.toml doesn't give the crate the version $(RUST_VERSION:v%=%)" >&2; exit 1; }
	@$(MAKE) --no-print-directory _check-agent-release AGENT=rust AGENT_VERSION='$(RUST_VERSION)'
	$(publish_crate) --dry-run
	@echo "Ready to release the Rust agent $(RUST_VERSION) from $$(git rev-parse --short HEAD)"

publish_crate = cd $(RUST_DIR) && cargo publish -p $(RUST_CRATE) --locked --all-features --target-dir target

_confirm-rust-release:
	@echo "About to publish $(RUST_CRATE) $(RUST_VERSION) to crates.io (the last tag: $(call last_agent_tag,rust))." \
		"A crates.io version can't be replaced."
	@echo "Don't press Ctrl-C when cargo offers it as it waits for crates.io: the tag comes after."
	$(ask_to_continue)

# The tag, the repository's record of the commit, comes last, since crates.io can still refuse the version, as it does
# one it has. cargo can also fail once crates.io has taken the version, as it does when it can't read the index
# afterwards, and then only the tag is missing. Whether this run published the version is the user's to say, since an
# earlier one can have, from another commit.
rust-release:  ## Check and publish the Rust agent as RUST_VERSION to crates.io, then tag it rust/v<version> (asks first)
	$(MAKE) rust-release-check
	@$(MAKE) --no-print-directory _confirm-rust-release
	@$(publish_crate) \
		|| { echo "ERROR: cargo publish failed, but crates.io may have taken the version even so. Look at" >&2; \
			echo "  https://crates.io/crates/$(RUST_CRATE)/$(RUST_VERSION:v%=%)" >&2; \
			echo "and, if this run published it, tag this commit with" >&2; \
			echo "  make _tag-head TAG=rust/$(RUST_VERSION)" >&2; exit 1; }
	@$(MAKE) --no-print-directory _tag-head TAG='rust/$(RUST_VERSION)' \
		|| { echo "ERROR: the version is published, but its tag isn't pushed; push it from this commit with" >&2; \
			echo "  make _tag-head TAG=rust/$(RUST_VERSION)" >&2; exit 1; }
	@echo "Published the Rust agent $(RUST_VERSION): https://crates.io/crates/$(RUST_CRATE)/$(RUST_VERSION:v%=%)"

# Step 8 of docs/RELEASE.md, once the release is tagged and on GitHub: fast-forwards master, which GitHub shows
# visitors, to the release, before gh-docs deploys the site from it. The push is never forced, so a master that moved
# since release-check is refused, not overwritten; master's branch protection lets only an admin push to it. A hotfix,
# released from master, has nothing to push.
release-promote: _require-version  ## Fast-forward master to the release (make release runs it before the docs deploy)
	@tagged=$$(git rev-parse -q --verify "refs/tags/$(VERSION)^{commit}"); \
	[ -n "$$tagged" ] && [ "$$tagged" = "$$(git rev-parse HEAD)" ] \
		|| { echo "ERROR: HEAD isn't tagged $(VERSION); make release-tag tags it" >&2; exit 1; }; \
	git push --quiet origin "HEAD:refs/heads/$(RELEASED_BRANCH)" \
		&& echo "Fast-forwarded $(RELEASED_BRANCH) to $$(git rev-parse --short HEAD), the $(VERSION) release"

tree:  ## Print Gradle dependency tree (quiet)
	$(GRADLE) -q dependencies

depends:  ## Print Gradle dependency report
	$(GRADLE) dependencies

# dependencyUpdates is marked incompatible with the configuration cache (build.gradle.kts), so a run with the cache on
# builds an entry only to discard it, and says so. --no-configuration-cache skips the cache for this run instead.
# build.gradle.kts gives the task a formatter that lists only what is behind; versions-all names the plugin's own plain
# report, which also lists everything up to date.
versions:  ## List the dependencies with newer versions, and any that could not be checked
	$(GRADLE) dependencyUpdates --no-configuration-cache --no-parallel

versions-all:  ## The plugin's full dependency report, up-to-date dependencies included
	$(GRADLE) dependencyUpdates --no-configuration-cache --no-parallel --output-formatter=plain

kdocs:  ## Generate Dokka HTML site
	$(GRADLE) dokkaGeneratePublicationHtml

# Hand upgrades of the docs site's lock wait out the 7 days Dependabot's cooldown does (.github/dependabot.yml): uv
# considers no file uploaded less than SITE_COOLDOWN ago. A cutoff given to uv lock is recorded in uv.lock, and a later
# `uv run --locked` without one, such as CI's docs build, rejects that lock; so a second, plain uv lock drops it,
# keeping the versions the first chose, since uv prefers the locked ones. A locked version uploaded less than
# SITE_COOLDOWN ago, such as a Dependabot security update's, goes back to the newest one before the cutoff; uv lists
# every change.
SITE_COOLDOWN := 7 days

check-site:  ## List what upgrade-site would change in the website dependencies (changes nothing)
	cd $(WEBSITE_DIR) && env -u VIRTUAL_ENV uv lock --upgrade --exclude-newer "$(SITE_COOLDOWN)" --dry-run

upgrade-site:  ## Upgrade the website dependencies, to versions at least 7 days old
	cd $(WEBSITE_DIR) && env -u VIRTUAL_ENV uv lock --upgrade --exclude-newer "$(SITE_COOLDOWN)" \
		&& env -u VIRTUAL_ENV uv lock

# CI's docs-site job, and docs.yml's site build before it adds the KDocs. zensical.toml checks snippet paths, so a
# moved snippet source fails the build. scripts/llms_export.py then writes the site's Markdown for LLMs: each page's
# index.md, with its snippets resolved, llms.txt (the repository's, with a link to each page's), and llms-full.txt.
build-site: clean-site  ## Build the docs site as CI does, from the locked dependencies, with its Markdown for LLMs
	cd $(SITE_DIR) && uv run --locked zensical build --clean
	cd $(SITE_DIR) && uv run --locked python ../../scripts/llms_export.py

clean-site:  ## Remove generated zensical site and cache
	rm -rf $(SITE_DIR)/site
	rm -rf $(SITE_DIR)/.cache

site: clean-site  ## Serve the docs site locally with zensical
	cd $(SITE_DIR) && uv run zensical serve

readme-diagram:  ## Regenerate the README diagram's light and dark versions from docs/prometheus-proxy.png
	uv run --script scripts/readme_diagram.py docs/prometheus-proxy.png docs/prometheus-proxy-light.png docs/prometheus-proxy-dark.png

publish-local: _require-version  ## Publish artifacts to the local Maven repository
	$(GRADLE) publishToMavenLocal

publish-local-snapshot: _require-version  ## Publish a -SNAPSHOT artifact to the local Maven repository
	$(GRADLE) -PoverrideVersion=$(SNAPSHOT_VERSION) publishToMavenLocal

# Both run Gradle without a daemon, so the Maven Central credentials, which the build is given, leave with it rather
# than staying in a daemon that outlives the publish.
publish-snapshot: _require-version _check-gpg-env _check-maven-central-env  ## Publish a -SNAPSHOT artifact to Maven Central
	$(GPG_ENV) $(MAVEN_CENTRAL_ENV) $(GRADLE) --no-daemon -PoverrideVersion=$(SNAPSHOT_VERSION) publishToMavenCentral

publish-maven-central: _require-version _check-gpg-env _check-maven-central-env  ## Publish a release artifact to Maven Central
	@$(MAKE) --no-print-directory _check-release-commit
	$(GPG_ENV) $(MAVEN_CENTRAL_ENV) $(GRADLE) --no-daemon publishAndReleaseToMavenCentral

# Gradle's documented upgrade procedure: the first run rewrites gradle-wrapper.properties using the *old* wrapper jar;
# the second run regenerates the wrapper itself with the new version. Both give the distribution's SHA-256, from
# Gradle's site, which the wrapper keeps as distributionSha256Sum, so it refuses a distribution that isn't the one
# upgraded to (December 4 audit, #9).
upgrade-wrapper: _require-gradle-version  ## Upgrade the Gradle wrapper to the catalog version
	sum=$$(curl -fsSL "https://services.gradle.org/distributions/gradle-$(GRADLE_VERSION)-bin.zip.sha256") || exit 1; \
	for run in first second; do \
		$(GRADLE) wrapper --gradle-version=$(GRADLE_VERSION) --distribution-type=bin --gradle-distribution-sha256-sum="$$sum" \
			|| exit 1; \
	done

# Fails, naming what's missing or wrong, unless GPG_SIGNING_KEY_ID is set, names the release key and no other, whose
# secret key gpg holds, and the keychain holds its passphrase, which GPG_ENV gives the publishing builds. It compares
# the primary fingerprint of each secret key the ID names, the fpr record after its sec record, never a subkey's, so
# Maven Central's signatures are made with the key the security guide gives, as SHA256SUMS.asc is (release-sums).
_check-gpg-env:
	@if [ -z "$$GPG_SIGNING_KEY_ID" ]; then \
		echo "ERROR: GPG_SIGNING_KEY_ID is not set" >&2; exit 1; \
	fi
	@keys="$$(gpg --with-colons --list-secret-keys "$$GPG_SIGNING_KEY_ID" 2>/dev/null \
		| awk -F: '$$1 == "sec" { primary = 1; next } primary && $$1 == "fpr" { printf "%s%s", sep, $$10; sep = " "; primary = 0 }')"; \
	if [ -z "$$keys" ]; then \
		echo "ERROR: no GPG secret key found for GPG_SIGNING_KEY_ID=$$GPG_SIGNING_KEY_ID" >&2; exit 1; \
	elif [ "$$keys" != "$(RELEASE_KEY_FINGERPRINT)" ]; then \
		echo "ERROR: GPG_SIGNING_KEY_ID=$$GPG_SIGNING_KEY_ID names $$keys, not the release key, $(RELEASE_KEY_FINGERPRINT), which the security guide gives" >&2; \
		exit 1; \
	fi
	@if [ -z "$$(security find-generic-password -a 'gpg-signing' -s 'gradle-signing-password' -w 2>/dev/null)" ]; then \
		echo "ERROR: keychain entry 'gradle-signing-password' (account 'gpg-signing') is missing or empty" >&2; exit 1; \
	fi

# Fails, naming the keychain entry and never its value, when either of Maven Central's credentials is missing or empty
_check-maven-central-env:
	@for entry in maven-central-username maven-central-password; do \
		if [ -z "$$(security find-generic-password -a 'maven-central' -s "$$entry" -w 2>/dev/null)" ]; then \
			echo "ERROR: keychain entry '$$entry' (account 'maven-central') is missing or empty; add it with: security add-generic-password -a maven-central -s $$entry -U -w" >&2; \
			exit 1; \
		fi; \
	done

_require-version:
	@[ -n "$(VERSION)" ] || { echo "ERROR: Could not determine project version from gradle.properties" >&2; exit 1; }

# Fails unless every demo's NEEDS_RELEASE_AFTER is a release below VERSION. It names the newest release that lacks
# what the demo shows: a demo's `make up` runs the release its docs give once that release is after NEEDS_RELEASE_AFTER
# and its images are on Docker Hub, and builds from the checkout otherwise. Set to VERSION or later, `make up` from the
# release's tag would build from source, needing a JDK, and say the release predates the demo. A demo whose value
# can't be read, one NEEDS_RELEASE_AFTER=x.y.z at the start of a line, fails too, rather than pass unchecked. sort -V
# orders versions as the demos' version_after does.
_check-demos-pull-release: _require-version
	@late=$$(for demo in $(DEMOS); do \
			f="demos/$$demo/demo.sh"; \
			n=$$(sed -n 's/^NEEDS_RELEASE_AFTER=//p' "$$f" 2>/dev/null); \
			case "$$n" in (''|*[!0-9.]*) ok=;; (*) ok=$$(echo "$$n" | grep -xE '[0-9]+\.[0-9]+\.[0-9]+');; esac; \
			if [ -z "$$ok" ]; then \
				echo "  $$f: no NEEDS_RELEASE_AFTER=x.y.z line"; \
			elif [ "$$n" = '$(VERSION)' ] || [ "$$(printf '%s\n%s\n' "$$n" '$(VERSION)' | sort -V | head -n 1)" != "$$n" ]; then \
				echo "  $$f: NEEDS_RELEASE_AFTER=$$n"; \
			fi; \
		done); \
	[ -z "$$late" ] || { printf 'ERROR: set NEEDS_RELEASE_AFTER to the newest release that lacks what the demo shows, ' >&2; \
		printf 'one below $(VERSION), or make up from the release would build from source:\n%s\n' "$$late" >&2; \
		exit 1; }

# Both changelogs' sections for VERSION, dated RELEASE_DATE, the day it runs: step 3 of docs/RELEASE.md dates them in
# the last change merged before make release, so a release cut on a day other than the one its changelogs give stops
# here, naming the date they give.
RELEASE_DATE ?= $(shell date +%F)
_check-changelogs: _require-version
	@found=$$(sed -n 's/^## \[$(VERSION)\] - \([0-9]\{4\}-[0-9]\{2\}-[0-9]\{2\}\)$$/\1/p' CHANGELOG.md | head -n 1); \
	[ -n "$$found" ] || { echo "ERROR: CHANGELOG.md has no dated '## [$(VERSION)] - YYYY-MM-DD' section" \
		"(step 3 of docs/RELEASE.md)" >&2; exit 1; }; \
	[ "$$found" = '$(RELEASE_DATE)' ] || { echo "ERROR: CHANGELOG.md dates $(VERSION) $$found, not $(RELEASE_DATE)," \
		"the day of the release (step 3 of docs/RELEASE.md)" >&2; exit 1; }
	@found=$$(awk -v h='## $(VERSION)' '$$0 == h { f = 1; next } f && NF { if ($$0 ~ /^_Released [0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]_$$/) print substr($$0, 11, 10); exit }' RELEASE_NOTES.md); \
	[ -n "$$found" ] || { echo "ERROR: RELEASE_NOTES.md has no '## $(VERSION)' section starting" \
		"'_Released YYYY-MM-DD_' (step 3 of docs/RELEASE.md)" >&2; exit 1; }; \
	[ "$$found" = '$(RELEASE_DATE)' ] || { echo "ERROR: RELEASE_NOTES.md dates $(VERSION) $$found, not" \
		"$(RELEASE_DATE), the day of the release (step 3 of docs/RELEASE.md)" >&2; exit 1; }

# The files step 2 of docs/RELEASE.md bumps (RELEASE_VERSION_FILES): each must name VERSION, and none may still have the
# previous release, PREVIOUS_RELEASE, where step 2 bumps it: an image tag or a Maven coordinate, a Maven <version> or
# the Spring Boot demo's <prometheus-proxy.version>, a chart's version or appVersion, the plugin manifest's "version",
# a git clone's --branch, the
# backticked examples in docker.md, docs/RELEASE.md, and the skill, the evals' judges' "such as `4.8.0`" and "at version
# 4.8.0", the tag in a raw.githubusercontent.com link, a GitHub release's page or download link, as the Quick Start's
# JAR tab has, or the line that opens the README's New Features section, "Version 4.8.0 adds:". Historical mentions,
# such as "Version 4.3.0 (released ...)", don't match. PREVIOUS_RELEASE is the release section below VERSION's in
# CHANGELOG.md unless it's given; given as VERSION, it lists every line of these files this catches (ReleaseCheckTest).
_check-version-files: _require-version
	@missing=$$(for f in $(RELEASE_VERSION_FILES); do grep -qF '$(VERSION)' "$$f" || echo "  $$f"; done); \
	[ -z "$$missing" ] || { printf 'ERROR: not bumped to $(VERSION) (step 2 of docs/RELEASE.md):\n%s\n' "$$missing" >&2; exit 1; }
	@prev='$(PREVIOUS_RELEASE)'; \
	[ -n "$$prev" ] || prev=$$(awk -v h='## [$(VERSION)]' 'f && /^## \[/ { sub(/^## \[/, ""); sub(/\].*/, ""); print; exit } index($$0, h) == 1 { f = 1 }' CHANGELOG.md); \
	[ -n "$$prev" ] || { echo "ERROR: CHANGELOG.md has no release section below [$(VERSION)]" >&2; exit 1; }; \
	p=$$(printf '%s' "$$prev" | sed 's/\./\\./g'); \
	stale=$$(grep -nE "(prometheus-(proxy|agent)|$(MAVEN_ARTIFACTS_PATTERN)):$$p([^0-9.]|\$$)|version>$$p</|^(version: $$p|appVersion: \"$$p\")\$$|\"version\": \"$$p\"|e\.g\., \`$$p\`|such as \`$$p\`|at version \`?$$p([^0-9.]|\$$)|\`$$p\` literal|--branch $$p( |\$$)|/prometheus-proxy/$$p/|/releases/(tag|download)/$$p([/)]|\$$)|^Version $$p adds:" \
		$(RELEASE_VERSION_FILES) | sed 's/^/  /'); \
	[ -z "$$stale" ] || { printf 'ERROR: still at the previous version, %s (step 2 of docs/RELEASE.md):\n%s\n' "$$prev" "$$stale" >&2; exit 1; }

_require-gradle-version:
	@[ -n "$(GRADLE_VERSION)" ] || { echo "ERROR: Could not determine gradle version from gradle/libs.versions.toml" >&2; exit 1; }
