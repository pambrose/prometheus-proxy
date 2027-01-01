# When a Scrape or an Agent Fails

Start from the agent's log, which says whether it connected and registered each path, and from the proxy's dashboard,
whose Paths view lists each path, its agent, and its last scrapes, and whose Activity view lists refusals.
[Troubleshooting](https://prometheus-proxy.com/troubleshooting/) has every case.

## Prometheus Gets an Error Scraping the Proxy

| Status | Usual cause                                                                                               | Fix                                                                                       |
|--------|-----------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------|
| 404    | No agent has the path: Prometheus's `metrics_path` isn't the agent's path with one leading slash, the agent didn't register it, or it was refused | Make `metrics_path: '/my_app_metrics'` match `path: my_app_metrics`; check the agent's log for the path's registration or refusal |
| 404    | The agent reached the target, which answered 404                                                          | Fix the path's `url`                                                                      |
| 503    | The path's agent disconnected, the agent couldn't reach the target, or the agent or proxy is too busy     | Check that the agent is running and connected, and that the target answers from the agent's host |
| 502    | The target answered 502, or the agent sent a response the proxy can't serve                               | Check the target, and the proxy's log, which names the problem                            |
| 413    | The response is past a size limit                                                                         | Raise `agent.http.maxContentLengthMBytes` (10 MB) or `proxy.internal.maxUnzippedContentSizeMBytes` (10 MB), or filter the path's metrics at the agent |
| 408    | The agent's fetch of the target ran out of time, `agent.scrapeTimeoutSecs` (15 seconds)                   | Fix the slow target, or raise `agent.scrapeTimeoutSecs` and Prometheus's `scrape_timeout` together |
| None: `context deadline exceeded` | Prometheus gave up at its `scrape_timeout` (10 seconds by default) before the agent answered: a target that never answers, a busy agent, or one that's stopped responding | As for a 408, and for a busy agent, raise `agent.http.maxConcurrentClients`. Set `agent.scrapeTimeoutSecs` below `scrape_timeout` to get a 408 for a target that never answers |

## The Agent Doesn't Connect or Register

- **`The proxy at <host:port> refused the agent's token`**, or `requires an agent token, and the agent sends none`: set
  the same token on both sides, `AGENT_TOKEN` (`--agent_token`) on the proxy and the agent, or the token of the agent's
  `proxy.auth` identity. An embedded agent's comes from `token()`, or `PROMETHEUS_AGENT_TOKEN` through
  `fromEnvironment()`; an `AGENT_TOKEN` in the app's environment takes precedence over it. A token read from a file may
  end in a line break, which a proxy or an agent through 4.11.0 can't use: take it out, or upgrade both.
- **`Cannot connect to proxy at <host:port>`:** the line ends with why, one of the next three. Through 4.11.0 it often
  ends with `UNAVAILABLE: io exception` instead, and the last `Caused by:` under it says why.
- **`Connection refused`, `UnknownHostException`, or a timeout, `connection timed out` or `DEADLINE_EXCEEDED`:** the
  agent can't reach the proxy's agent port, 50051 unless `--agent_port` set another. Check the host the agent dials, and
  that the port is published or open in the firewall.
- **`through the HTTP proxy at …` with a 407 or 403:** the HTTP proxy the agent goes out through, `HTTPS_PROXY`'s or
  `agent.proxy.httpProxy`'s, wants a login in its URL (407), or doesn't tunnel to that port (403), often any but 443.
  With a 503, it can't reach the proxy, as when Docker set `HTTPS_PROXY` and the proxy's host is a container's or a
  compose service's name: set the agent's `NO_PROXY` to that name.
- **A TLS handshake fails:** the agent needs the CA that signed the proxy's certificate
  (`unable to find valid certification path`), and the certificate must carry the host name the agent dials
  (`No subject alternative … matching <host> found`), or the agent sets `tls.overrideAuthority`, as an embedded agent's
  `PROMETHEUS_PROXY_AUTHORITY` does. With mutual TLS, the agent presents a certificate the proxy trusts too
  (`CERTIFICATE_REQUIRED`). `not an SSL/TLS record` means the agent has TLS settings and the proxy has none.
- **`Multi-segment path not supported`, or `Invalid path`:** the path has a `/` or `\` inside it, either
  percent-encoded or not, or whitespace, a control character, an invisible formatting character, `?`, or `#`, or it is
  `.` or `..`, perhaps followed by `;` parameters. Use one segment, such as `my_app_metrics`.
- **`Agent identity '…' denied registration of path /…`:** the agent's `proxy.auth` identity has no pattern that
  covers the path. Add one, or rename the path.
- **A path served by another agent:** without consolidated mode, the last agent of an identity to register a path takes
  it over, and the one that had it waits to take it back. An agent whose token is another identity's (`proxy.auth`) is
  refused the path while it's served. Give each agent paths of its own, or set `agent.consolidated = true` on every
  agent of the path, all of one identity, and give each one's series a label that tells them apart, or Prometheus drops
  the others' as duplicates.

## An Embedded Agent Stays Off or Fails

- **`No proxy is set`:** set `PROMETHEUS_PROXY` (with `fromEnvironment()`), the builder's `proxy`, the Ktor plugin's
  or the starter's `prometheus-proxy.agent.proxy`, or `PROXY_HOSTNAME`. Without a proxy, the agent stays off by design,
  so a developer's machine runs the app without it.
- **The agent refuses to start, naming a library too old for it:** the build resolves kotlinx-coroutines below 1.11.0,
  the Prometheus Java client below 1.7.0, protobuf-java below 4.31.1, or a Netty its gRPC can't run on. On Spring Boot,
  set the property the message names; otherwise, declare the newer version, or for Netty import its BOM, as
  [embedding.md](embedding.md) says.
- **`NoSuchMethodError`, `NoClassDefFoundError`, or `ClassNotFoundException` once the agent is a dependency:** the build
  gives a library both use at two versions, or at one that's wrong for the app. [embedding.md](embedding.md) says which
  BOM to import, or what to exclude, for the Prometheus client, gRPC, Netty, Kotlin, Ktor, and Jetty.
- **A start that fails is only logged:** `startIfConfigured()` logs why and returns null, and the plugin and the
  starter keep the app running. Add an `onFailure` handler to be told, or use `start()`, the Ktor plugin's
  `required = true`, or the starter's `required: true`, to have it throw or fail the app instead.
- **`java.net.BindException: Address already in use`** on one machine: the app's port, often 8080, is the proxy's
  scrape port too. Move the app to another port.
- **A setting has no effect:** its key is misspelled or doesn't exist. The agent or the proxy logs
  `<key> isn't a setting, so it has no effect` at startup, with the nearest setting when one is near, and the Ktor
  plugin does the same for its own `prometheus-proxy.agent` names. Fix the key against
  [Agent Configuration](https://prometheus-proxy.com/configuration/agent/), or use the builder's method for it.

[Debugging an Embedded Agent](https://prometheus-proxy.com/embedded-debugging/) covers its logging, its admin
endpoints, and its dashboard.
