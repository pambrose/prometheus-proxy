---
name: publishing-release
description: Use when publishing prometheus-proxy to Maven Central, cutting a release, running a snapshot publish, or bumping the project version — covers the Maven Central coordinates, GPG and Maven Central credential prerequisites, and the version-bump checklist.
---

# Publishing prometheus-proxy

Published to Maven Central as `com.pambrose:prometheus-proxy`, with the Spring Boot starter
(`spring-boot-starter/`) as `com.pambrose:prometheus-proxy-spring-boot-starter` and the Ktor plugin (`ktor-plugin/`)
as `com.pambrose:prometheus-proxy-ktor`, at the same version, which every publish task releases too. No JitPack.

Repository declarations are centralized in `settings.gradle.kts` via `dependencyResolutionManagement(FAIL_ON_PROJECT_REPOS)` and resolve solely from Maven Central.

## Publish targets

Snapshot and Maven Central release Make targets (`publish-snapshot`, `publish-maven-central`) need the GPG signing setup and the Maven Central credentials, and their prerequisites validate both up-front (`make release-check` runs both checks too):

- `make _check-gpg-env`: `GPG_SIGNING_KEY_ID` is set (to the release key, `RELEASE_KEY_FINGERPRINT`, the fingerprint the security guide gives), GPG holds its secret key, and the keychain entry `gradle-signing-password` (account `gpg-signing`) holds its passphrase. The publish targets sign as the maintainer's other projects do: they export the key, which has GPG ask for its passphrase in the terminal, and give it to Gradle in memory (`GPG_ENV`) with the keychain's passphrase, running Gradle with `--no-daemon`. Run them and `make release` from a terminal.
- `make _check-maven-central-env`: the keychain entries `maven-central-username` and `maven-central-password` (account `maven-central`) hold a central.sonatype.com user token's name and password. The targets pass them to Gradle as `ORG_GRADLE_PROJECT_mavenCentralUsername` / `ORG_GRADLE_PROJECT_mavenCentralPassword` in the publishing command's environment only; don't put them in `~/.gradle/gradle.properties`, which every Gradle build on the machine reads. Add each once with `security add-generic-password -a maven-central -s <entry> -U -w`, which asks for the value.

`make release` cuts a release from `develop`, where pull requests go, once the version bump and changelogs are merged there: it gates with `make release-check` (clean, up-to-date `develop`, which `master` can fast-forward to, whose GitHub checks passed, including each CI job `RELEASE_REQUIRED_JOBS` lists; both changelogs have a section for the version dated the day it runs, so date them in the last change before `make release`; the bumped files name it and no longer have the previous version where it's bumped, the raw config links, the Quick Start's JAR links, and the line that opens the README's New Features section included; every demo's `NEEDS_RELEASE_AFTER` is below it; `make rust-release` has published the version of the Rust agent `rust/Cargo.toml` gives, which the docs have users add, and the agent hasn't changed since; the same goes for `make go-release` and the Go agent's last tag; not already on Maven Central or Docker Hub; GPG, the Maven Central credentials, Docker, and elan, for the Lean proofs, ready), runs `make all-tests` and `make distro`, asks once whether to go on, then for the release key's passphrase, publishes to Maven Central and Docker Hub, runs `make docker-verify`, pushes the release tag (`make release-tag`), which the docs' `git clone --branch` commands check out, creates the GitHub release on it with the JARs, the images' digests in `IMAGE_DIGESTS`, and a signed `SHA256SUMS` of both (`make release-sums`), and `RELEASE_NOTES.md`'s section as its notes (`make github-release`, which finishes a draft a stopped run left and checks a published, immutable release rather than changing it; `make github-release-notes` prints the notes), fast-forwards `master`, the default branch GitHub shows visitors, to the release (`make release-promote`), and deploys the docs site from it with `make gh-docs` (a push never deploys the site, so it changes only with a release). A hotfix goes to `master` from a `hotfix/` branch and releases with `make release RELEASE_BRANCH=master`, then `master` is merged into `develop` with a merge commit (`docs/RELEASE.md`'s Hotfixes). The Homebrew tap and the evals of the coding-agent skill (`make llm-evals`, then `make llm-evals-check`, with the pass added to `docs/llm-evals.md`'s Results) stay manual; it prints both steps. See `docs/RELEASE.md`.

Leave the checkout alone while `make release` runs: each target that publishes from it (`publish-maven-central`, `docker-push`, `release-tag`, `github-release`) fails unless HEAD is the commit `make release-check` passed, with nothing changed. Finish a release that stopped with the remaining targets, from that same commit (`git switch --detach <commit>`); in another clone or worktree, add `RELEASE_COMMIT=<commit>` to each command.

The Go agent (`go/`) has versions and a release of its own, `make go-release GO_VERSION=v0.1.0`, which pushes its `go/v<version>` tag (`docs/RELEASE.md`'s The Go Agent), and so has the Rust agent (`rust/`), `make rust-release RUST_VERSION=v0.1.0`, which publishes its crate to crates.io and then pushes its `rust/v<version>` tag (The Rust Agent there); `make release` publishes neither, so publish each that has something new just before it (`docs/RELEASE.md`'s step 4): `make release-check` refuses a release until the Go agent is tagged and the Rust agent's version is on crates.io and tagged, and while either has changed since.

## Bumping the version

When bumping the version, update `version` in `gradle.properties` and every hard-coded `4.11.0` literal (`git grep -n` for the outgoing version):

- `README.md` and `llms.txt` — Docker tag examples + Maven Central dependency block, and `llms.txt`'s Maven coordinates in its table of ways to run the agent (README's **New Features** paragraph is replaced with the new release's summary)
- `etc/compose/proxy.yml` — proxy and agent image tags
- `examples/cloud-proxy/docker-compose.yml` — proxy image tag
- `charts/prometheus-{proxy,agent}/Chart.yaml` — `version` and `appVersion` (the image tag the charts deploy)
- `website/prometheus-proxy/docs/{getting-started,docker}.md` — Docker pull/run examples
- `website/prometheus-proxy/docs/getting-started.md` — the JAR tab's release page and download links (`releases/tag/…`, `releases/download/…/`)
- `src/test/kotlin/website/{DockerExamples,EmbeddedAgentExamples,KubernetesExamples}.txt` — snippet sources the website's Docker, Embedded Agent, and Kubernetes pages include
- `README.md`, `llms.txt`, `website/prometheus-proxy/docs/grafana.md`, and `src/test/kotlin/website/{DockerExamples,GettingStarted,ConfigExamples}.txt` — the release tag in the `raw.githubusercontent.com` config and dashboard links
- `README.md`, `llms.txt`, `demos/{basics,network,nginx,kubernetes,ktor,spring-boot,plain-kotlin,go,rust}/README.md`, and `website/prometheus-proxy/docs/{basics-demo,network-demo,nginx-demo,kubernetes-demo,ktor-demo,spring-boot-demo,plain-kotlin-demo,go-demo,rust-demo,getting-started}.md` — the `git clone --branch` tag the demos and the Helm install check out
- `demos/spring-boot/app/pom.xml` — `prometheus-proxy.version`, the release the Spring Boot demo builds against
- `plugins/prometheus-proxy/.claude-plugin/plugin.json` — `version`; and `plugins/prometheus-proxy/skills/prometheus-proxy/{SKILL.md,references/embedding.md,references/standalone.md}` — coordinates and image tags, whose code blocks are copies of snippet sections (`AgentSkillTest`)
- `plugins/prometheus-proxy/evals/{docker-tls/graders/criteria.md,ktor-plugin/graders/criteria-build.md,plain-java/graders/criteria-build.md,spring-boot-starter/graders/criteria-build.md}` — the release the evals' judges expect, which a rerun fails correct work without
- this line, and step 2 of `docs/RELEASE.md`

`RELEASE_VERSION_FILES` in the `Makefile` lists the same files for `make release-check`; keep it in step. Once both changelogs have the new version's section, `make _check-version-files` lists any of them that doesn't name it yet, and any line still at the previous release.

Don't bump `NEEDS_RELEASE_AFTER` in `demos/*/demo.sh`: it's the newest release that lacks what the demo shows, and a demo's `make up` runs the release the docs give once it's after that and its images are on Docker Hub, building from the checkout until then, so it needs no change at a bump or a release. Set it to the latest release on Docker Hub only when a demo comes to use something no release has yet; `make release-check` requires it below the version.

The Homebrew formulae need no edit for a bump: `etc/homebrew/prometheus-{proxy,agent}.rb` hold `@VERSION@` / `@SHA256@` placeholders that `make homebrew-formulae` fills in from the published GitHub release (step 9 of `docs/RELEASE.md`).

Leave historical mentions alone (`CHANGELOG.md`, `RELEASE_NOTES.md`, `docs/archive/`). The release flow itself is documented in `docs/RELEASE.md`.
