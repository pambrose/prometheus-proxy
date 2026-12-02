# Using a Coding Agent Page Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A Reference page, "Using a Coding Agent", that gives a coding agent's user the skill's install, the docs as
Markdown, and a checked block of rules to paste into their app's `AGENTS.md`.

**Architecture:** The paste-in block lives in a docs snippet file, included into the page inside a fenced block. The
misc specs check it as they check the skill: `WebsitePages.prose` takes its text, so `WebsiteConfigKeysTest` checks
its config keys and `DashboardMetricNamesTest` its series, and `LlmsTxtTest` checks its links, its fences, and that it
names no version.

**Tech Stack:** Zensical docs site (pymdownx.snippets), Kotest `StringSpec` misc specs.

**Spec:** `docs/superpowers/specs/2026-12-01-coding-agent-page-design.md`

## Global Constraints

- The page's title and nav label: `Using a Coding Agent`. File: `website/prometheus-proxy/docs/coding-agents.md`.
- Say "coding agent" in full, never "agent" alone, for Claude Code, Codex, and the like: "agent" is the Prometheus
  agent everywhere else in the docs.
- Headings are Chicago title case.
- The paste-in block names no version number, has no fenced code inside it, and links only with absolute
  `https://prometheus-proxy.com/…` URLs, since it's read in the user's repository.
- No tab sets on the page: a new label would need `DocsTabLabelsTest`'s `PAGE_LABELS`, and the install forms read fine
  as consecutive blocks.
- Don't touch Home (`docs/index.md`), the skill, or `llms.txt`. No Context7.
- Commit nothing until the user says to (their standing instruction).

## Review Focus

1. **The block pasted under the user's own headings**: a reader expects it to nest, so it opens with a `##` heading,
   never `#`. (Task 1's test asserts the first line.)
2. **A fence inside the block** would end the page's outer fence and spill the rest onto the page as prose. (Task 1's
   test asserts no ```` ``` ```` line.)
3. **A relative link in the block** works on the site but is dead once pasted into a repository. (Task 1's test
   asserts every link is absolute.)
4. **The page's Markdown copy** (`site/coding-agents/index.md`), which `llms.txt` links, must carry the block resolved,
   not the `--8<--` marker. (Task 2's verification step greps the built file.)
5. **"Agent" read as the Prometheus agent** where the page means the coding agent. (Whole-branch review reads for it.)

---

### Task 1: The Paste-In Block and Its Checks

**Files:**
- Create: `src/test/kotlin/website/CodingAgent.txt`
- Modify: `src/test/kotlin/io/prometheus/misc/WebsitePages.kt` (the `prose` map, and a new `codingAgentBlock`)
- Modify: `src/test/kotlin/io/prometheus/misc/LlmsTxtTest.kt` (new cases, and the class comment)

**Interfaces:**
- Produces: the snippet section `CodingAgent.txt:agents-md`, which Task 2's page includes as
  `--8<-- "CodingAgent.txt:agents-md"`.
- Produces: `WebsitePages.CODING_AGENT_BLOCK` (`"src/test/kotlin/website/CodingAgent.txt"`) and
  `WebsitePages.codingAgentBlock: String`, the section's text without its marker lines. `prose` gains it under the key
  `CODING_AGENT_BLOCK`.

- [ ] **Step 1: Write the failing specs in `LlmsTxtTest`**

```kotlin
"every link the coding agent block makes to the docs site should reach a page it has, and the section it names" {
  val links = WebsitePages.SITE_LINK.findAll(WebsitePages.codingAgentBlock).toList()
  links.shouldNotBeEmpty()
  links.filterNot { WebsitePages.reaches(it) }.map { it.value }.shouldBeEmpty()
}

// It's pasted under an app's own headings, inside the page's fenced block, and read in the app's repository.
"the coding agent block should nest under a heading, hold no fence, link absolutely, and name no version" {
  val block = WebsitePages.codingAgentBlock
  block.lines().first() shouldStartWith "## "
  block.lines().filter { it.trimStart().startsWith("```") }.shouldBeEmpty()
  RELATIVE_LINK.findAll(block).map { it.value }.toList().shouldBeEmpty()
  VERSION.findAll(block).map { it.value }.toList().shouldBeEmpty()
}
```

with `RELATIVE_LINK = Regex("""]\((?!https://)[^)]*\)""")` and `VERSION = Regex("""\b\d+\.\d+\.\d+\b""")` in the
companion. Add `WebsitePages.codingAgentBlock` reading the `agents-md` section of `CODING_AGENT_BLOCK` (lines between
`--8<-- [start:agents-md]` and `--8<-- [end:agents-md]`), and add it to `prose`.

- [ ] **Step 2: Run them to see them fail**

Run: `./gradlew unitTest --tests 'io.prometheus.misc.LlmsTxtTest' --rerun`
Expected: FAIL, the snippet file missing.

- [ ] **Step 3: Write `CodingAgent.txt`'s `agents-md` section**

A `## Prometheus Proxy` heading, one sentence on what the app uses Prometheus Proxy for (at the version its build
names), then these rules as a bulleted list, each a sentence or two:
1. Before writing code or config for it, read `https://prometheus-proxy.com/llms.txt` and the pages it links for the
   task; the docs describe the latest release, and Upgrading an Embedded Agent
   (`https://prometheus-proxy.com/embedded-upgrading/`) says what changed since an older one.
2. Use only settings that exist, prefer the builder's typed methods to `setting(key, value)`, and after a change check
   the startup log for `isn't a setting, so it has no effect`, which names the nearest setting.
3. Prometheus scrapes the proxy's scrape port, `8080`, with the path as `metrics_path`, one leading slash.
4. Secrets come from the environment: `fromEnvironment()` reads `PROMETHEUS_PROXY`, `PROMETHEUS_AGENT_TOKEN`, and
   `PROMETHEUS_PROXY_CERT`.
5. Start and stop an embedded agent with the app: `startIfConfigured()`, and close the `EmbeddedAgentInfo` it returns,
   or let the Ktor plugin or the Spring Boot starter do both.

Above the section, a comment line in the snippet files' style saying what the section is and that the specs check it.

- [ ] **Step 4: Run the specs that read it**

Run: `./gradlew unitTest --tests 'io.prometheus.misc.LlmsTxtTest' --tests 'io.prometheus.misc.WebsiteConfigKeysTest' --tests 'io.prometheus.misc.DashboardMetricNamesTest' --tests 'io.prometheus.misc.CliReferenceTest' --rerun`
Expected: PASS.

- [ ] **Step 5: Prove each check bites, then revert**

Edit the block four times, one at a time, running the matching spec each time and expecting it to fail: a key
`agent.scrapeTimeoutSec` in a code span (`WebsiteConfigKeysTest`), a link to `https://prometheus-proxy.com/no-such-page/`
(`LlmsTxtTest`), a relative link `[x](embedded-agent.md)` (`LlmsTxtTest`), and `4.8.0` (`LlmsTxtTest`). Revert each, and
`git diff src/test/kotlin/website/CodingAgent.txt` shows only the intended section.

- [ ] **Step 6: Lint the specs**

Run: `./gradlew lintKotlinTest detekt`
Expected: BUILD SUCCESSFUL.

### Task 2: The Page, Its Links, and the Changelogs

**Files:**
- Create: `website/prometheus-proxy/docs/coding-agents.md`
- Modify: `website/prometheus-proxy/zensical.toml` (Reference `nav`, after Glossary)
- Modify: `website/prometheus-proxy/docs/reference/index.md` (a card after Glossary's)
- Modify: `README.md` ("Building with an AI Coding Assistant")
- Modify: `CHANGELOG.md`, `RELEASE_NOTES.md` (Unreleased, Documentation)

**Interfaces:**
- Consumes: `CodingAgent.txt:agents-md` from Task 1.

- [ ] **Step 1: Write the page**

Front matter: an `icon` (a lucide name, such as `lucide/bot`) and a one-sentence `description`. Then `# Using a Coding
Agent`, an intro of a sentence or two, and these sections:
- `## Install the Skill`: what the skill does (from `plugins/prometheus-proxy/README.md`'s list, condensed); the
  one-step command for Claude Code 2.1.275 or later, the two-step form for earlier versions, and the shell form, each
  in a `text` block as the plugin's README gives them; then, for another coding agent, copy
  `plugins/prometheus-proxy/skills/prometheus-proxy`, in the Agent Skills format, to where it reads skills (Claude
  Code: `.claude/skills/`). Name another coding agent's skills directory only after checking its docs.
- `## The Docs as Markdown`: `llms.txt`, `llms-full.txt`, and a page's `index.md`, as `llms.txt`'s intro gives them,
  and that a coding agent without the skill can be pointed at `llms.txt`.
- `## Rules for Your App's AGENTS.md`: a sentence on pasting it into `AGENTS.md` or `CLAUDE.md`, then
  ```` ```markdown ```` around `--8<-- "CodingAgent.txt:agents-md"`.
- `## Check What It Wrote`: the WARN (`<key> isn't a setting, so it has no effect; did you mean <setting>?`), the
  agent's `Registered <target> as /<path> …` line, and `curl -i http://localhost:8080/<path>` through the proxy,
  linking Troubleshooting and Debugging an Embedded Agent.

- [ ] **Step 2: Add it to `nav`, the Reference index, and the README**

`{ "Using a Coding Agent" = "coding-agents.md" },` after Glossary in `zensical.toml`; a card in `reference/index.md`
after Glossary's, in its style; and in `README.md` the heading becomes `### Building with a Coding Agent`, keeping the
install line, with a link to `https://prometheus-proxy.com/coding-agents/` for the rest.

- [ ] **Step 3: Add the changelog entries**

`CHANGELOG.md` Unreleased › Documentation and `RELEASE_NOTES.md` Unreleased › Documentation: one concise entry each,
user-facing in the release notes, no implementation narrative.

- [ ] **Step 4: Build the site and check the Markdown copy**

Run: `make build-site`
Expected: success; then `grep -c 'isn.t a setting' website/prometheus-proxy/site/coding-agents/index.md` is at least
2 and `grep -c -- '--8<--' website/prometheus-proxy/site/coding-agents/index.md` is 0, and
`grep coding-agents website/prometheus-proxy/site/llms.txt` lists the page under Reference.

- [ ] **Step 5: Run the misc specs and the lint and build gate**

Run: `./gradlew unitTest --tests 'io.prometheus.misc.*' --rerun`
Expected: PASS.
Run: `./gradlew detekt && ./gradlew lintKotlinMain lintKotlinTest && ./gradlew build -x test`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 6: Look at the page**

Run: `make site`, open `http://localhost:8000/coding-agents/` (the port it prints), in light and dark, and at phone
width: the block shows as one fenced block with a copy button, and the Reference section lists the page.
