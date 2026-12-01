# Warn on unknown config keys

## Intent

HOCON ignores a key it doesn't know, so a setting that doesn't exist, misspelled or made up, has no effect and nothing
says so. People make that mistake, and coding assistants make it more often: they write plausible keys. This is step 4
of the LLM-support plan (steps 1 and 2 are #657 and #658). After it, a start with such a key logs a WARN that names the
key and the nearest real setting, so a person or an assistant reading the log can fix it.

## Goals

- The agent and the proxy warn once at startup for each key under their own section (`agent` or `proxy`) that
  `config/config.conf` doesn't declare.
- The warning covers every way a setting arrives: a config file or URL, `-D`, a `Config` passed to `startAsyncAgent`,
  `EmbeddedAgentConfig`'s `setting()`, and the Ktor plugin's and the Spring Boot starter's `settings` maps, all of which
  end up in the tree `AgentOptions` reads.
- The warning suggests the nearest declared key, such as
  `agent.maxConcurrentClients isn't a setting, so it has no effect; did you mean agent.http.maxConcurrentClients?`.
- The Ktor plugin also warns for a key of its own `prometheus-proxy.agent` section that it doesn't read.

## Non-goals

- Failing on an unknown key. A shared config file may hold keys meant for something else, and a key that a release
  retired still loads.
- Keys outside the agent's or proxy's own section, such as a shared file's `proxyMetricsHost`, or the proxy's section in
  an agent's config.
- The Spring Boot starter's own properties. Spring binds them, and its configuration metadata already flags an unknown
  name in an IDE.
- A declared key given another shape, such as a value where the schema has an object. `ConfigVals` rejects nearly
  every such config as it reads it; the exception is an object in a list of strings, such as `proxy.auth[0].paths`,
  which tscfg reads as its text.

## Constraints

- `config/config.conf`, the tscfg schema `ConfigVals` is generated from, is the one list of settings; `reference.conf`
  is only a skeleton. The check reads that schema, packaged in the jar, and never a second list.
- `ConfigFileKeysTest` keeps checking the repository's configs and docs, through the same comparison as the runtime.
- A config that loads today keeps loading, with the same effect; the only change is the log.

## Approaches

- **The schema in the jar, one shared comparison (chosen).** Package `config/config.conf` as a resource, and move
  `ConfigFileKeysTest`'s comparison into main code, where the test reuses it. One source, already handling list entries
  such as `agent.pathConfigs[0].url`.
- **Reflection over `ConfigVals`.** Its generated classes name every key, but reading list entries' types from
  generated generics is fragile.
- **A key list generated at build time.** A build step that produces what the schema file already is.

## Decided

- WARN, not fail; one line per key; at startup, once the config is final (after `-D` settings), where `BaseOptions`
  builds `ConfigVals`.
- The suggestion is the closest declared key under the same section, found by the key's last segment or by edit
  distance, and left out when nothing is close.
- The rule in `llms.txt` and the skill ("nothing says so") changes to say the agent and proxy warn; the docs that say a
  misspelled key does nothing, and `setting()`'s KDoc, change too.

## Left to the builder

- Where the comparison lives, and its names; how "close" is measured, within the shape above.
- How the Ktor plugin knows its own names (the ones `FileSettings` and the plugin read).
- Tests: the comparison (unknown key, nested key, list entry, wrong shape, suggestion or none), the startup warning for
  the agent and the proxy, the embedded `setting()` path, and the Ktor plugin's section.
