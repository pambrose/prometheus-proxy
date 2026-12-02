# Using a Coding Agent: Docs Page Design

Step 3 of the LLM support plan (steps 1, 2, and 4 merged as #657, #658, and #659).

## Intent

Anyone who builds an app with Prometheus Proxy using a coding agent (Claude Code, Codex, Cursor, and others) should
find, on one page, everything the project offers that agent: the skill, the docs as Markdown, and a few rules to keep in
the app's repository. Before this page, that was scattered across the README's install line, the plugin's README, and
`llms.txt`.

## Goals

- A Reference page, **Using a Coding Agent** (`website/prometheus-proxy/docs/coding-agents.md`), in `nav` after
  Glossary and in `reference/index.md`'s list.
- It covers:
  1. **Install the Skill.** Claude Code's one-step `/plugin install prometheus-proxy --marketplace
     pambrose/prometheus-proxy` (2.1.275 or later), the two-step form for earlier versions, and the shell form. For
     other coding agents, copy `plugins/prometheus-proxy/skills/prometheus-proxy`, which is in the Agent Skills format,
     to where they read skills.
  2. **The Docs as Markdown.** `llms.txt`, `llms-full.txt`, and each page's `index.md`.
  3. **Rules for the App's AGENTS.md.** A short block to paste into the app's `AGENTS.md` or `CLAUDE.md`, kept in
     `src/test/kotlin/website/CodingAgent.txt` and included with a snippet marker.
  4. **Check What It Wrote.** The startup WARN for a key that isn't a setting, the agent's `Registered … as /<path>`
     log line, and a `curl` through the proxy.
- The README's "Building with an AI Coding Assistant" becomes "Building with a Coding Agent" and links to the page,
  keeping its install line.
- The misc specs check the paste-in block's config keys and its links to the docs site.

## Non-Goals

- No change to the skill, `llms.txt`, or Home (`docs/index.md` stays as it is).
- No Context7.
- No evals (step 5).

## Anti-Goals

- A third full copy of the rules, beside `SKILL.md` and `llms.txt`'s Rules section, which would drift.
- A version literal in the paste-in block: it goes stale in the user's repository once they upgrade, and would join
  `RELEASE_VERSION_FILES`.
- "Agent" alone for a coding agent anywhere on the page, since the docs use "agent" for the Prometheus agent.

## Constraints

- The page, `llms.txt`, and the `.md` copies go live together at the next release, so the page needs no "after the
  next release" caveat. The README's link to the page doesn't reach it until then.
- `make build-site` runs `scripts/llms_export.py`, which fails on a page `nav` leaves out.
- The existing specs skip fenced blocks: `WebsitePages.prose` drops them, so `WebsiteConfigKeysTest` doesn't see the
  block's keys, and `ConfigFileKeysTest` checks only HOCON blocks.
- Reader-facing headings are Chicago title case. Copy follows the docs' plain style.

## Approaches

1. **A short block that points to `llms.txt` and carries the few rules coding agents most often get wrong** (chosen):
   the block stays small enough to paste, and the full rules live in the skill and `llms.txt`.
2. **The skill's whole Rules section, condensed:** complete, but a third copy to keep in step with the other two.
3. **Only a pointer to `llms.txt`:** the shortest, but a coding agent that never fetches it gets none of the rules.

## Decisions

- The page's title is "Using a Coding Agent", the user's choice over "Using an AI Coding Assistant".
- The block names no version. It tells the coding agent to take the version from the app's build and to read
  Upgrading an Embedded Agent for what changed.
- The block's rules: read `llms.txt` (or the skill) before writing code or config; use only settings that exist, and
  check the startup log for `isn't a setting, so it has no effect`; Prometheus scrapes the proxy, with the path as
  `metrics_path`; secrets come from the environment; start and stop an embedded agent with the app.
- The block's keys and links are checked by extending the existing specs, not by a new spec.

## Left to the Builder

- The exact wording, the section order within each part, and the page's icon and front-matter `description`.
- Whether to name other coding agents' skill directories, which only goes in if checked against their docs.
- How the specs reach the snippet file, as long as a misnamed key or a dead link in it fails one.
