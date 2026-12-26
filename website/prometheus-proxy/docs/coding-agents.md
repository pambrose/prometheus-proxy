---
icon: lucide/bot
description: >-
  What the project gives a coding agent, such as Claude Code or Codex, that builds an app with Prometheus Proxy: a
  skill to install, the docs as Markdown, and rules to keep in the app's repository.
---

# Using a Coding Agent

A coding agent, such as Claude Code or Codex, that builds an app with Prometheus Proxy can read the project's
instructions as it works: a skill to install, the docs as Markdown, and a block of rules to keep in the app's
repository. Then check what it wrote as you would check your own.

## Install the Skill

The skill helps a coding agent:

- choose between a standalone agent and one embedded in the app;
- embed the agent in a JVM app, directly or with the Ktor plugin or the Spring Boot starter, or in a Go or Rust
  program;
- configure the proxy and standalone agents, with tokens and TLS;
- write Prometheus's scrape config for the proxy's paths;
- find why a scrape through the proxy fails.

Its examples are the docs', which the project's build compiles and tests.

In Claude Code 2.1.275 or later:

```text
/plugin install prometheus-proxy --marketplace pambrose/prometheus-proxy
```

In earlier versions, add the marketplace, then install the plugin:

```text
/plugin marketplace add pambrose/prometheus-proxy
/plugin install prometheus-proxy@prometheus-proxy
```

Or from a shell:

```bash
claude plugin marketplace add pambrose/prometheus-proxy
claude plugin install prometheus-proxy@prometheus-proxy
```

### Other Coding Agents

The skill is in the [Agent Skills](https://agentskills.io/) format, so another coding agent that reads the format can
use its directory,
[`plugins/prometheus-proxy/skills/prometheus-proxy`](https://github.com/pambrose/prometheus-proxy/tree/master/plugins/prometheus-proxy/skills/prometheus-proxy),
as it is. Copy it to where the coding agent reads skills, such as `.agents/skills/` in the app's repository for Codex,
or `.claude/skills/` for Claude Code. From the app's repository:

```bash
tmp=$(mktemp -d)
git clone --depth 1 https://github.com/pambrose/prometheus-proxy.git "$tmp"
mkdir -p .agents/skills
cp -R "$tmp/plugins/prometheus-proxy/skills/prometheus-proxy" .agents/skills/
```

## The Docs as Markdown

Every page of these docs is also served as Markdown, with its code examples in place, for a coding agent to read: add
`index.md` to a page's URL, as in <https://prometheus-proxy.com/embedded-agent/index.md>.

- [`llms.txt`](https://prometheus-proxy.com/llms.txt) tells a coding agent what the project is, which way to run the
  agent, and the rules for its code and config, then links to each page's Markdown.
- [`llms-full.txt`](https://prometheus-proxy.com/llms-full.txt) holds every page but the demos' in one file.

Point a coding agent without the skill at `llms.txt` before it starts. The rules below do that for every session.

## Rules for Your App's AGENTS.md

A coding agent reads the instructions in a repository's `AGENTS.md` at the start of every session. Paste this block into
your app's, so the coding agent reads the docs before it writes code or config for Prometheus Proxy, and avoids the
mistakes that make a setting do nothing or a scrape fail:

```markdown
--8<-- "CodingAgent.txt:agents-md"
```

## Check What It Wrote

Three checks show that the code and config work:

1. **Every setting exists.** At startup, the agent and the proxy each log a WARN for every key in their config section
   that isn't a setting, naming the nearest setting when one is near. A coding agent that names a setting from memory
   can name one that never existed:

    ``` { .text .pp-output title="The agent's log" }
    agent.scrapeTimeoutSec isn't a setting, so it has no effect; did you mean agent.scrapeTimeoutSecs?
    ```

    Spring Boot ignores a `prometheus-proxy.agent` property it doesn't know, so check a Spring Boot app's against the
    starter's [Properties](spring-boot-starter.md#properties).

2. **The agent registered its paths.** Its log says it connected to the proxy, then registered each path, with the
   target it scrapes, or `in-process` for a registry it reads:

    ``` { .text .pp-output .pp-output--ok title="The agent's log" }
    Connected to proxy at localhost:50051 using plaintext
    Registered in-process as /my_app_metrics with labels {} (static)
    ```

    A Go or Rust program's says `The agent is connected`, with how many paths it registered (See the First Scrape, for
    [Go](go-agent.md#see-the-first-scrape) and [Rust](rust-agent.md#see-the-first-scrape)).

3. **The path scrapes through the proxy,** as Prometheus will scrape it:

    ```bash
    curl -i http://localhost:8080/my_app_metrics
    ```

    <span class="pp-status pp-status--ok">HTTP/1.1 200 OK</span>, followed by the metrics, means every hop works.

When one of them fails, [Troubleshooting](troubleshooting.md) goes through the causes, and
[Debugging an Embedded Agent](embedded-debugging.md) shows where an embedded agent logs and what else to look at.
