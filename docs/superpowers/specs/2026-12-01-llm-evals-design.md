# LLM Evals: Design

Step 5 of the LLM support plan (steps 1 to 4 merged as #657, #658, #662, and #659).

## Intent

Measure whether the prometheus-proxy skill makes a coding agent's work correct, against the same coding agent without
the skill, on the tasks users bring to it; and rerun that measurement after the skill, the docs, or a release changes.
The numbers say whether the skill earns its install, and the failures say what to fix in the skill or the docs next.

## Goals

- **An eval suite** of eight cases under `plugins/prometheus-proxy/evals/`, run by `claude plugin eval` with its
  no-plugin baseline arm, so every case runs with and without the skill:
  1. `ktor-plugin`: embed the agent in a Ktor app with the Ktor plugin.
  2. `spring-boot-starter`: embed it in a Spring Boot 4.1 app with the starter.
  3. `plain-java`: embed it in a plain Java app with `EmbeddedAgentConfig.builder()`.
  4. `docker-tls`: a Docker Compose proxy and agent pair, with TLS from PEM environment variables.
  5. `helm-two-clusters`: Helm values for the proxy in one cluster and the agent in another.
  6. `ha-pair`: two proxies, an agent that fails over between them (`agent.proxy.endpoints`), and Prometheus scraping
     both with `static_configs`.
  7. `metric-filter`: an agent config that drops metric families from a path's scrape (`agent.filters`).
  8. `scrape-config`: Prometheus's scrape config for a proxy's paths.
- **A check script**, run after the suite on the runs it kept, for what no grader can check:
  - the JVM cases' sources compile against the released artifacts from Maven Central, in a Maven project the repo
    owns, set up as `etc/consumer-check` is (its `ktor` and `spring-boot-starter` profiles);
  - every case names no setting that doesn't exist: an `agent.*` or `proxy.*` key in a HOCON file or a Helm value's
    config, a `setting()` key, a `prometheus-proxy.agent.*` Spring Boot property, a key of the Ktor plugin's
    `prometheus-proxy.agent` section, an environment variable the agent or the proxy would read (in a compose file, a
    Helm value, or code), or a key of a chart's values. HOCON and `setting()` keys are compared as `ConfigFileKeysTest`
    compares them (`SettingsSchema` against `config/config.conf`), so the two never disagree; the properties against
    the starter's configuration metadata; variables against the ones the release reads (`EnvVars` and
    `fromEnvironment()`'s); values keys against the chart's `values.yaml` at the release, since the charts have no
    schema and `helm lint` accepts any key;
  - the deployment cases' files pass their tools' own checks, run with the `Makefile`'s pinned images: `docker compose
    config` for a compose file, the `helm-lint` target's `helm lint --strict`, `helm template`, and kubeconform for
    Helm values, and `promtool check config` for a scrape config;
  - it reads the suite's `aggregate-result.json` too, and prints one table, a row per case, arm, and run, with the
    suite's score and each check's result.
- **`docs/llm-evals.md`**: what the suite measures and why; how to run the suite and the check; each case's prompt and
  pass criteria in a sentence; how to scrape each case's output through its demo by hand; and a results section with a
  row per pass (date, Claude Code version, model, skill version, and each case's with and without results), holding
  the first pass's results.
- **Make targets**: `make llm-evals` runs the suite with the flags below, and `make llm-evals-check` runs the check on
  the newest results. Neither is in CI or `make all-tests`.

## Non-Goals

- Running in CI or any required check: a pass is about 48 Claude Code runs on the user's account.
- Fixing what the evals find in the skill, the docs, or `llms.txt`. Those become follow-ups.
- Evaluating `llms.txt` or the Using a Coding Agent page's block on their own.
- Context7.

## Anti-Goals

- **Running anything the coding agent wrote**: its build files, scripts, or code. The harness warns against running
  anything in a kept run's directory, and a Gradle build file is code. The check copies the source and config files
  out and builds them in a project the repo owns.
- **A prompt that gives the answer away**: one that names the skill, the docs site, a setting, or an artifact
  coordinate tells the baseline arm what the skill would have. Prompts read as a user's request.
- **A case graded only by a model's reading** where a deterministic check exists.

## Constraints

- `claude plugin eval` in Claude Code 2.1.334:
  - Cases must sit below the plugin, so they're copied into each user's plugin cache on install. They're small text
    files.
  - Graders are `regex` (over the reply, the trace, or a written file's contents), `file_exists`, `tool_used`,
    `tool_order`, `llm`, and `baseline`. None runs a command.
  - Results go to `evals/results/<timestamp>/` (`aggregate-result.json` and `report.html`), which must be
    git-ignored. The report publishes to claude.ai unless `--no-publish` is passed.
  - `--keep-temp` keeps each run's directory. Each run's `tracePath` in the result JSON is `<run>/out/trace.jsonl`,
    and the coding agent's files are in `<run>/sealed/home/cwd/`, which `chmod 700` on `<run>` and `<run>/sealed`
    opens. A trial run on 2026-12-01 confirmed this layout.
  - Bash, Write, Edit, WebFetch, and WebSearch are gated, granted with `--allow-tools`.
  - Under `--ablation with-without`, a `tool_used: Skill` grader is an unscored indicator that the skill fired.
  - The baseline arm runs in a fresh config directory, so a skill the user installed doesn't leak into it.
- The release the skill names, 4.8.0, predates the startup WARN for a setting that doesn't exist, so the settings
  check can't read the agent's log.
- The live docs site describes 4.8.0, and its `llms.txt` and Markdown copies go live only at the next release.
- `AgentSkillTest` and `claude plugin validate . --strict` must stay green with `evals/` in the plugin.

## Approaches

1. **By hand, as the plan first had it:** a document of prompts and pass criteria, run in a scratch project. The
   cheapest to build, with real compiles and scrapes, but every rerun takes the user hours.
2. **A `claude plugin eval` suite alone:** one command reruns everything and scores with against without, but the
   compile and scrape checks become a model's reading of the code.
3. **The suite, a check script, and scrapes by hand** (chosen by the user): the suite runs the cases and their text
   checks; the script compiles and checks what each run wrote; the user scrapes a few cases' output through a demo.
   Rerunning is two commands, and a made-up API or setting fails a real check.

## Decisions

- Approach 3, the user's choice.
- The eight cases are the plan's.
- A JVM case passes when its sources compile against Maven Central and it names no setting that doesn't exist; a
  deployment case when its files pass their tools' checks and it names none.
- **Both arms can search the web and fetch pages** (WebFetch and WebSearch), the user's choice: the measure is the
  skill against what a coding agent finds online. Until the next release, the live site describes 4.8.0 without
  `llms.txt` or the Markdown copies, so the baseline arm should gain once they're live, which measures that work too.
- **The builder runs the first pass**, the user's choice: one case in both arms first, then its cost goes to the user,
  who approves the full pass with a cost ceiling (`MAX_COST`). Its results go in `docs/llm-evals.md` in the same pull
  request.

Calls I made, for the user to check:

- **A run passes when the suite's scored graders and every check pass.** The tools' checks mostly confirm syntax
  (`promtool check config` takes a `metrics_path` with two leading slashes, or a target on the agent port), so the
  graders catch the wrong turns and the check catches what a model's reading misses. The results give each case's
  pass rate in each arm, and the table shows which part failed.
- **The scrapes by hand use only config the coding agent wrote**, dropped into a demo's own setup: `scrape-config`,
  `metric-filter`, and `ha-pair`'s Prometheus and agent configs, in the basics and network demos. Nobody runs the
  coding agent's code or compose file; the JVM cases' compile is their check. Their results get a column of their
  own, filled for the passes that ran them.

- **The other tools, in both arms:** Read, Glob, Grep, Write, Edit, and Skill; no Bash. Without Bash, the coding
  agent can't build, so runs stay short and alike, and the check does the building.
- **Each run starts in an empty directory.** The prompt describes the app and asks for the files a user would add or
  change, such as the app's source, its build file, and its config, so the check finds them. No scaffold scripts,
  which need `--scaffold` and run bash.
- **Graders per case:** `file_exists` for the files the task needs; `regex` over those files for the right artifact
  and for known wrong turns (such as a `metrics_path` with two leading slashes, or a token written into a committed
  file); one `llm` grader holding the case's pass criteria; and the `tool_used: Skill` indicator. The judge is the
  tool's default model, overridable.
- **Defaults of `make llm-evals`:** three runs a case in each arm, the user's default model, `--keep-temp`, and
  `--no-publish`, overridable with `CASE=`, `RUNS=`, `MODEL=`, `JUDGE_MODEL=`, `MAX_COST=` (`--max-cost-usd`), and
  `PUBLISH=1`.
- **The check builds against the release the skill names** (`plugin.json`'s `version`), from Maven Central.

## Left to the Builder

- Each prompt's wording, and each grader's patterns and criteria.
- The script's language and where it lives, and how the settings check reaches `SettingsSchema`, which is
  `internal` to the main source set.
- The Maven project the check compiles in, and how it picks a case's profile.
- Which charts the Helm check renders against: the release's or the checkout's.
- What becomes of the kept run directories once the check has read them.
- Which demo each case's by-hand scrape uses, and the steps.
