# Release Creation

The version is defined once in `gradle.properties` (`version=…`) and read from there by Gradle, the
`Makefile` (`VERSION`), and the Docker image tags. `BuildConfig.APP_RELEASE_DATE` and
`BuildConfig.BUILD_TIME` are generated from the time of the commit the build is from, so there is no release
date to edit by hand.

Pull requests go to `develop`. `master`, the default branch GitHub shows visitors, holds the last release: only
`make release` moves it, fast-forwarding it to the release commit, and a hotfix (see [Hotfixes](#hotfixes)).
`AGENTS.md`'s Branches section has the rules.

Steps 1-3 are edits to merge to `develop`. After that, publish the Go and Rust agents if either has something new
(step 4), and `make release` runs steps 4-8 from a clean, up-to-date `develop` checkout. It first runs
`make release-check`, which publishes nothing and fails unless:

- the working tree is clean, on `develop`, and matches `origin/develop`, and `origin/master` is an ancestor of it, so
  `master` can fast-forward to the release;
- every GitHub check for that commit has passed, and each CI job `RELEASE_REQUIRED_JOBS` in the `Makefile` lists
  ran for it and passed;
- both changelogs have a section for the version dated the day it runs (`## [VERSION] - YYYY-MM-DD` in
  `CHANGELOG.md`, and `_Released YYYY-MM-DD_` under `## VERSION` in `RELEASE_NOTES.md`), which the last change merged
  before `make release` sets (step 3);
- every file step 2 lists mentions the version, and none still has the previous release's version where step 2
  bumps it (an image tag, the Maven coordinate or `<version>`, the Spring Boot demo's `<prometheus-proxy.version>`, a
  chart's `version` or `appVersion`, a `git clone`'s `--branch`, the backticked examples, the tag in a
  `raw.githubusercontent.com` link, a GitHub release's page or download link, as the Quick Start's JAR tab has, or the
  line that opens the README's New Features section, `Version … adds:`);
- every demo's `NEEDS_RELEASE_AFTER` is below the version, so `make up` from the release's tag pulls the release's
  images instead of building the proxy and agent from source (step 2);
- `make go-release` has published the Go agent, which the docs have users add: `origin` has the newest `go/v<version>`
  tag in the commit's history, and neither the agent's code nor its dependencies have changed since (step 4);
- `make rust-release` has published the version of the Rust agent `rust/Cargo.toml` gives, which the docs have users
  add: crates.io has it, not yanked, `origin` has its tag, and neither the agent's code nor its dependencies have
  changed since (step 4);
- the version isn't a pre-release, its tag (if one exists) points at this commit, and none of the agent, the Spring
  Boot starter, and the Ktor plugin is already on Maven Central at it, nor the images on Docker Hub;
- the GPG setup and Maven Central credentials `publish-maven-central` needs are in place (step 6), Docker is
  running, and elan is installed, for the Lean proofs `make all-tests` checks.

It then runs `make advisories`, which fails if a security advisory covers a library the release ships, though it only
lists one of low or medium severity that has no fixed version, `make all-tests` (every test, Lincheck, the container
suite, `make tla-checks-full`, the full TLA+ checks, whose slower reconnect config CI runs only when `specs/tla/`
changes, and `make lean-checks`, the Lean proofs, which CI doesn't run) and `make distro`, names the commit and asks
whether to go on, asks for the release key's passphrase (step 6), publishes to Maven Central and Docker Hub, checks the
published images with `make docker-verify`, tags the commit as the version and pushes the tag with `make release-tag`,
creates the GitHub release on the tag with the JARs and their signed checksums (`make github-release`, step 7),
fast-forwards `master` to the release with `make release-promote`, and deploys the docs site from it with `make
gh-docs`. The tag and the GitHub release come first because the site's `git clone --branch` commands check out the tag,
and its Quick Start downloads the release's JARs. It ends by printing the Homebrew step (step 9) and the evals (step
10), which stay manual. Run `make release-check` on its own to see what's still missing. If a release stops after
publishing somewhere, finish it with the remaining targets, since `release-check` refuses a version that is already
published. `develop` needs no change meanwhile: the demos build the proxy and agent from the checkout until the
release's images are on Docker Hub (step 2).

Leave the checkout as it is until the release is done, since everything it publishes has to be the commit that CI and
the tests checked. `make release-check` keeps the commit it passed in the checkout's git directory, and each target that
publishes from the checkout (`make publish-maven-central`, `make docker-push`, `make release-tag`, and
`make github-release`) fails on any other commit, and on a working tree with changes. They look only as they start, so
one that's running doesn't notice a change made while gpg asks for the passphrase or an image builds; the next one does.
So finish a release that stopped from the same commit:

- If `develop` has moved on, check the commit out, with the `git switch --detach <commit>` that the failure gives, run
  the remaining targets, then go back with `git switch develop`.
- In another clone, or another worktree, check the commit out and add `RELEASE_COMMIT=<commit>` to each command.
  `make release` names the commit when it asks whether to go on.

Merging doesn't deploy the site; only a release does. The docs workflow (`.github/workflows/docs.yml`) builds the
site and the KDocs on every push to `develop` or `master`, as a check `make release-check` requires, but deploys only
from a `workflow_dispatch`, which `make release` starts with `make gh-docs` once it has published and moved `master`.
So the live site describes the last release, which its visitors can install, until the next one: docs changes merged
in between, steps 1-3 included, wait for it. A fix the live site can't wait for is a [hotfix](#hotfixes): once it's
merged to `master`, `make gh-docs` deploys it.

1) Bump `version` in `gradle.properties` (the single source of truth).

2) Update the `4.11.0` literals to the new version everywhere they are hard-coded
   (`git grep -n` for the outgoing version finds them all):
   - `README.md` — the Docker tag examples and the Maven Central dependency block. Also replace the
     previous release's summary paragraph in the **New Features** section with one for the new version;
     the earlier releases' summaries live in `RELEASE_NOTES.md`, which the section links.
   - `llms.txt` — the Docker tag examples, the Maven coordinates in its table of ways to run the agent, and the
     Embedded dependency block.
   - `etc/compose/proxy.yml` — the proxy and agent image tags.
   - `examples/cloud-proxy/docker-compose.yml` — the proxy image tag.
   - `charts/prometheus-proxy/Chart.yaml` and `charts/prometheus-agent/Chart.yaml` — `version` and `appVersion`
     (the image tag the charts deploy by default).
   - `website/prometheus-proxy/docs/getting-started.md` and `docker.md` — the Docker pull and run examples, plus
     the explicit-version-tag tip in `docker.md`, and the Quick Start's JAR tab, whose release page and download links
     (`releases/tag/…` and `releases/download/…/`) name the release.
   - The release's tag in the `raw.githubusercontent.com` links, so a reader runs the released images and JARs with
     the configs and dashboards released with them: `README.md`, `llms.txt`, the website's `grafana.md`, and the
     snippet sources `DockerExamples.txt`, `GettingStarted.txt`, and `ConfigExamples.txt`.
   - `src/test/kotlin/website/DockerExamples.txt`, `EmbeddedAgentExamples.txt` (Gradle and Maven), and
     `KubernetesExamples.txt` — snippet sources included by the website's Docker, Embedded Agent, and
     Kubernetes pages, so the published site shows whatever version is here.
   - The `git clone --branch` tag the demos and the Helm install check out, so a reader runs the scripts released with
     the images they pull: `README.md` and `llms.txt`, `demos/basics/README.md`, `demos/network/README.md`,
     `demos/nginx/README.md`, `demos/kubernetes/README.md`, `demos/ktor/README.md`,
     `demos/spring-boot/README.md`, `demos/plain-kotlin/README.md`, `demos/go/README.md`, and `demos/rust/README.md`,
     and the website's `basics-demo.md`, `network-demo.md`, `nginx-demo.md`, `kubernetes-demo.md`, `ktor-demo.md`,
     `spring-boot-demo.md`, `plain-kotlin-demo.md`, `go-demo.md`, `rust-demo.md`, and `getting-started.md`.
   - `demos/spring-boot/app/pom.xml` — `prometheus-proxy.version`, the release of the Spring Boot starter the Spring
     Boot demo's roastery builds against with `make up`.
   - The plugin users' coding assistants install: `plugins/prometheus-proxy/.claude-plugin/plugin.json`'s `version`,
     the release its skill describes, and the coordinates and image tags in `skills/prometheus-proxy/SKILL.md` and its
     `references/embedding.md` and `references/standalone.md`. Their code blocks are snippet sections, so bump the
     snippet files first and copy each block from its section, which `AgentSkillTest` checks.
   - The judges of the plugin's evals that name the release, whose reruns fail correct work otherwise:
     `plugins/prometheus-proxy/evals/docker-tls/graders/criteria.md`, and `ktor-plugin/graders/criteria-build.md`,
     `plain-java/graders/criteria-build.md`, and `spring-boot-starter/graders/criteria-build.md` there.
   - This step, and the matching line in `.claude/skills/publishing-release/SKILL.md`.

   `RELEASE_VERSION_FILES` in the `Makefile` lists these files for `make release-check`; keep it in step with this
   list. Once both changelogs have the new version's section, `make _check-version-files`, which `make release-check`
   runs, lists any of these files that doesn't name the version yet, and any line still at the previous release.
   `make site-version` prints the version the website's pages, its snippets, and `examples/` now give, and fails if
   they give more than one.

   Leave historical and illustrative mentions alone: `CHANGELOG.md`, `RELEASE_NOTES.md`, `docs/archive/`, the release
   reference in `.claude/rules/dashboard-constraints.md`, the `-PoverrideVersion` snapshot example in `AGENTS.md`, and
   the tag and title examples in step 7. `docs/PRODUCT.md` names the latest GitHub release as a product signal;
   refresh it if it should stay current.

   Leave each demo's `NEEDS_RELEASE_AFTER`, in `demos/*/demo.sh`, alone too: it isn't the version the docs give, but
   the newest release that lacks what the demo shows. A demo's `make up` runs the release the docs give once that
   release is after `NEEDS_RELEASE_AFTER` and its images are on Docker Hub, and builds the proxy and agent from the
   checkout until then. So from the bump until `make release` pushes the images, however long a release that stops
   partway takes to finish, `make up` on `develop` builds from the checkout, and once they're pushed, it pulls them,
   with no change on release day. When a demo comes to use something no release has yet, set its value to the latest
   release on Docker Hub (`DashboardMetricNamesTest` catches one left behind, but only for a new series);
   `make release-check` refuses a release while any demo's value isn't below the version, since
   `make up` from the release's tag would then build from source.

3) Update `CHANGELOG.md` and `RELEASE_NOTES.md` with the changes in this release, renaming each file's
   `Unreleased` section to the new version. Open `RELEASE_NOTES.md`'s section with a paragraph that sums up the
   release: `make release` gives the section to the GitHub release as its notes (step 7). Date both sections with the
   release day (`## [VERSION] - YYYY-MM-DD` and `_Released YYYY-MM-DD_`) in the last change merged before
   `make release`: `make release-check` refuses a date other than the day it runs, so a release cut later than planned
   dates them again first.

4) Verify everything passes before merging: `make tests` (or `make all-tests` to also run Lincheck, the
   Docker-based container suite, the full TLA+ checks, and the Lean proofs). Once they're merged and CI has passed, and
   just before `make release`, publish the agents that have something new, since the README, the coding-agent skill, and
   the docs site tell users to add them:
   - `make go-release` ([The Go Agent](#the-go-agent)), if the agent has changed since its last tag, or has none yet.
     `make release-check` fails without it, and lists the changes. To see them earlier, run
     `git log --oneline go/v0.1.0.. -- go`, with the last tag, which also lists the changes to its tests, examples, and
     README, for which no new version is needed.
   - `make rust-release` ([The Rust Agent](#the-rust-agent)), if `rust/Cargo.toml` has a version crates.io doesn't.
     `make release-check` fails without it. It also fails if the agent has changed since that version, which then needs
     a new one, merged first. `git log --oneline rust/v0.1.0.. -- rust/src rust/Cargo.toml`, with the last tag, lists
     the changes, so look before the day of the release.

5) Build the standalone fat jars: `make distro`. This produces `build/libs/prometheus-agent.jar` and
   `build/libs/prometheus-proxy.jar`.

6) Publish the release artifacts to Maven Central, the agent (`com.pambrose:prometheus-proxy`), the Spring Boot
   starter (`com.pambrose:prometheus-proxy-spring-boot-starter`, from `spring-boot-starter/`), and the Ktor plugin
   (`com.pambrose:prometheus-proxy-ktor`, from `ktor-plugin/`), at the same version: `make publish-maven-central` (runs
   `./gradlew publishAndReleaseToMavenCentral`, which publishes all three). To publish a
   snapshot instead, use
   `make publish-snapshot`, which needs the same setup. Each target's prerequisites, which `make release-check`
   runs too, check that setup first and name what's missing:
   - `_check-gpg-env`, the signing key: `GPG_SIGNING_KEY_ID` is set, to the release key, the one whose fingerprint the
     security guide's Verifying a Release section gives (`RELEASE_KEY_FINGERPRINT`); GPG holds its secret key; and the
     keychain entry `gradle-signing-password` (account `gpg-signing`) holds its passphrase.
   - `_check-maven-central-env`, the Maven Central credentials: the keychain entries `maven-central-username` and
     `maven-central-password` (account `maven-central`) hold a user token's name and password from
     central.sonatype.com. The targets pass them to Gradle in the publishing command's environment only, so keep
     them out of `~/.gradle/gradle.properties`, which every Gradle build on the machine reads. Add each entry once
     with the command below, which asks for the value, so it stays out of the shell's history:

     ```bash
     security add-generic-password -a maven-central -s maven-central-username -U -w
     security add-generic-password -a maven-central -s maven-central-password -U -w
     ```

   The release signs as the maintainer's other projects do. The target exports the key from GPG, which asks for its
   passphrase in the terminal, and gives it to Gradle in memory, with its passphrase from the keychain entry, so run
   `make release` from a terminal. Gradle runs without a daemon, so the key and the Maven Central credentials leave
   with the build. `make release` asks for the passphrase after you've said to go on, before it publishes to Maven
   Central, and it signs `SHA256SUMS` with GPG, which asks again only if gpg-agent no longer holds it.

7) The release on GitHub (https://github.com/pambrose/prometheus-proxy/releases), which `make release` creates with
   `make github-release` once it has pushed the tag, before it deploys the docs site, so the Quick Start's JAR
   downloads work from the start:
   - **Tag**: the version with no `v` prefix (e.g. `4.0.1`), which `make release-tag` pushed.
   - **Title**: the version with a `v` prefix (e.g. `v4.0.1`).
   - **Description**: `RELEASE_NOTES.md`'s section for the version, its headings a level up and each paragraph and
     list item on one line, since GitHub shows a release's line breaks as written, then a full-changelog link
     (e.g. `**Full Changelog**: https://github.com/pambrose/prometheus-proxy/compare/<prev>...<new>`).
     `make github-release-notes` prints it. To correct a published release's notes, fix `RELEASE_NOTES.md`, then
     replace them with `make github-release-notes > notes.md` and `gh release edit <version> --notes-file notes.md`.
   - **Assets**: `build/libs/prometheus-agent.jar`, `build/libs/prometheus-proxy.jar`, and
     `build/libs/prometheus-proxy-<version>-sources.jar`, which `make distro` builds, and `IMAGE_DIGESTS`,
     `SHA256SUMS`, and its signature, `SHA256SUMS.asc`, which `make release-sums` writes beside them, once it has built
     the JARs again if another commit's are there.
     `IMAGE_DIGESTS` names each image by its digest, so it needs the images on Docker Hub (step 8), and `SHA256SUMS`
     gives the SHA-256 of the JARs and `IMAGE_DIGESTS`; the security guide's Verifying a Release section shows how to
     check them.

   The repository's releases are immutable: once published, a release's files can't change. So `make github-release`
   creates the release as a draft, uploads the files to it one at a time, and publishes it only once the draft has every
   one, the same as this build's. A run that a dropped connection stops leaves the draft, and running
   `make github-release` again finishes it, uploading only the files it lacks. Each file gets three tries a run, and
   counts once the draft has it, even when the upload reported a failure, as `gh` does when its retry of an upload whose
   reply was lost finds the file there. A release it finds published is checked, as is one it just published: the
   target fails if one of its files is missing or isn't this build's, or its `SHA256SUMS.asc` isn't the release key's
   signature.

8) Build and push the multi-arch Docker images: `make docker-push`. This tags both `:latest` and
   `:<version>`, and gives each platform an SBOM and the full provenance of its build; it refuses to push pre-release
   versions (`-SNAPSHOT`/`-rc`/`-beta`/`-alpha`) as `:latest`. `make docker-verify` checks every platform is there,
   with both. Once it passes, push the release tag with `make release-tag`, which the docs' clone commands
   check out, create the GitHub release on it with `make github-release` (step 7), fast-forward `master` to the release
   with `make release-promote`, so GitHub shows visitors its README and files, then deploy the docs site from `master`
   with `make gh-docs`, so it shows the new version; `make gh-status` lists the docs workflow's runs. The push to
   `master` is never forced, and its branch protection lets only an admin make it.

   Once its deploy has finished, check that the site serves its Markdown for LLMs, which `make build-site` writes and
   CI builds but nothing checks once deployed: `llms.txt` and `llms-full.txt`, and a page's `index.md` with its code
   examples in place of its snippet markers. Each `curl` fails on a status other than 2xx, and the last line prints
   `ok` only when the page's Markdown has its code and no marker:

   ```bash
   curl -fsS https://prometheus-proxy.com/llms.txt | head -1
   curl -fsS -o /dev/null -w '%{http_code} %{size_download}\n' https://prometheus-proxy.com/llms-full.txt
   page=$(curl -fsS https://prometheus-proxy.com/embedded-agent/index.md) \
     && grep -q 'embeddedAgent {' <<<"$page" && ! grep -q -- '--8<--' <<<"$page" && echo ok
   ```

9) Update the Homebrew formulae once the GitHub release is published: `make homebrew-formulae`, then commit and
   push the tap. The target downloads the release's `prometheus-proxy.jar` and `prometheus-agent.jar`, checks them
   against its `SHA256SUMS` once `SHA256SUMS.asc` shows the release key signed it, and writes `Formula/prometheus-proxy.rb` and `Formula/prometheus-agent.rb` into a clone of
   [pambrose/homebrew-tap](https://github.com/pambrose/homebrew-tap) at `../homebrew-tap` (set `HOMEBREW_TAP_DIR`
   to use another path). The formulae's sources are in `etc/homebrew/` in this repository; change them there, not
   in the tap. The push starts the tap's CI, which audits both formulae, installs and tests them on macOS and Linux,
   and scrapes a metrics endpoint through the installed proxy and agent; check that it passes at
   https://github.com/pambrose/homebrew-tap/actions.

10) Run the evals of the coding-agent skill against the release, which is on Maven Central now, as the check needs:
    `make llm-evals`, then `make llm-evals-check`. Add the pass to the Results in `docs/llm-evals.md`, a table like the
    first pass's, with its date, the Claude Code version, the model, and the skill's version, and list what each
    with-skill failure got wrong as a follow-up for the skill or the docs. A full pass costs about $13 at list price;
    `MAX_COST` caps it (`docs/llm-evals.md` has the options).

## The Go Agent

The Go agent (`go/`) is versioned apart from the proxy, and `make release` doesn't publish it. A tag, `go/v<version>`,
does, which `make go-release` makes and pushes from a clean, up-to-date `develop` checkout:

```bash
make go-release GO_VERSION=v0.1.0
```

It first runs `make go-release-check`, which publishes nothing, and fails unless:

- `GO_VERSION` is a release version of v0 or v1, as `v0.1.0`; v2 would need another module path;
- the checkout is `origin`'s `develop` (`RELEASE_BRANCH`), with no change of its own;
- no other commit has the version's tag, here or on `origin`;
- CI's `go` job, which runs `make go-check`, `make go-demo-check`, and `make go-conformance`, passed for the commit
  itself, as the pull request that brought it may have skipped the job.

It then asks before it pushes the tag, and has Go's module proxy fetch the version, so `go get` finds it and pkg.go.dev
lists it. If that last step fails, the version is published all the same: run the `go list` command it prints. Don't ask
for a version, with `go get` or `go list`, before its tag is pushed: the module proxy remembers one it couldn't find for
up to 30 minutes.

- A version is permanent: the module proxy keeps it, whatever becomes of its tag. Fix a bad one with a new version,
  whose `go.mod` retracts it.
- While the module is v0, a change to its API raises the minor version, and any other the patch.
- Don't create a GitHub release for the tag: it could take **Latest** from the proxy's.
- The docs site's Go Agent page, like every page, goes live only with the proxy's next release, so publish a version
  just before that release (step 4 above), whose page then describes what `go get` gives. `make release-check` refuses
  the release without it.

## The Rust Agent

The Rust agent (`rust/`) is versioned apart from the proxy too, by the `version` in `rust/Cargo.toml`. `make
rust-release` publishes its crate, `prometheus-proxy-agent`, to crates.io, from a clean, up-to-date `develop` checkout
of a commit that has the version, and then tags the commit `rust/v<version>`:

```bash
make rust-release RUST_VERSION=v0.1.0
```

It needs a crates.io token, which `cargo login` saves. It first runs `make rust-release-check`, which publishes nothing,
and fails unless:

- `RUST_VERSION` is a release version, as `v0.1.0`, and the one `rust/Cargo.toml` gives;
- the checkout and the tag are as `make go-release-check` requires;
- CI's `rust` job, which runs `make rust-check`, `make rust-demo-check`, and `make rust-conformance`, passed for the
  commit itself;
- cargo builds the crate from what its package would hold (`cargo publish --dry-run`).

It then asks before it publishes. `make rust-release` can't be run again once crates.io has the version, so if it stops
before it says it published the agent, look at the
[crate's versions](https://crates.io/crates/prometheus-proxy-agent/versions). `cargo publish` can fail after crates.io
has taken the version, or be interrupted, as cargo itself offers while it waits for the version to be available. If that
run published it, only the tag is missing: from the same commit, run `make _tag-head TAG=rust/v0.1.0`, with its version.
`make rust-release` prints the command when `cargo publish` or the tag's push fails, but not when you interrupt it.

- A version is permanent. `cargo yank` keeps new projects off a bad one, and only a new version fixes it.
- While the crate is 0.x, a change to its API raises the minor version, and any other the patch. A breaking release of
  `prometheus-client`, whose `Registry` the API takes, is such a change.
- For the next version, change `version` in `rust/Cargo.toml`, and run `cargo update -w` in `rust` and in
  `demos/rust/app`, which gives each one's `Cargo.lock` the version too (`RustReleaseTest` checks). A new minor version
  changes the docs' `version = "0.1"` as well, which `RustAgentDocsTest` checks. Merge the change to `develop` before
  the release.
- As with the Go agent, don't create a GitHub release for the tag, and expect the docs site's Rust Agent page only with
  the proxy's next release. crates.io shows `rust/README.md`, which links to that page, so publish the first version
  just before that release, which `make release-check` refuses without it.

## Hotfixes

A fix the last release can't wait for goes to `master`, since `develop` holds work the release doesn't have:

1. Branch from `master` with a `hotfix/` name (`git switch -c hotfix/<name> origin/master`), the only branches the
   `Base Branch` check lets into `master`, and open its pull request with `gh pr create --base master`. For a docs fix,
   that's the whole change: once it's merged, `make gh-docs` deploys it.
2. For a patch release, make steps 1-3 on the hotfix branch too, and once it's merged, run
   `make release RELEASE_BRANCH=master` from an up-to-date `master` checkout. `make release-promote` then has nothing
   to push.
3. Merge `master` into `develop`, through a branch of `develop`:

   ```bash
   git fetch origin
   git switch --no-track -c merge-master-into-develop origin/develop
   git merge --no-ff origin/master
   git push -u origin merge-master-into-develop
   gh pr create --base develop
   ```

   Where the changelogs conflict, keep `develop`'s `Unreleased` section above the hotfix's. Once the pull request's
   checks pass, merge it with a merge commit, never a squash: `gh pr merge <number> --merge`. `develop` then holds
   everything `master` does, so the next release fast-forwards `master` again; `make release-check` fails one that
   couldn't.

   Don't open the pull request from `master` itself. `develop`'s branch protection refuses a branch that lacks any of
   its commits, as `master` does, and GitHub's **Update branch** button would merge `develop` into `master`.
