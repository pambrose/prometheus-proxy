---
icon: lucide/user-plus
---

# Onboarding a Team

When several teams share one proxy, each team, meaning a group that runs its own agents, gets an
[identity](security/index.md#per-agent-identities-and-path-authorization) of its own: a name, a token, and the path
patterns its agents may register. Identities are read only at startup, so adding one restarts the proxy, and every
team's agents reconnect. Plan it as a change to shared infrastructure: a proxy that can't read the new identity doesn't
start, and while it's down no team's paths are scraped. Step 3 checks for that before the restart, and
[If It Doesn't Come Back](#if-it-doesnt-come-back) puts the proxy back as it was.

## 1. Choose a Prefix and Make a Token { #choose-a-prefix-and-make-a-token }

Agree with the team on a prefix that every one of its paths will start with, such as `team_b_`, and generate its token:

```bash
openssl rand -hex 32
```

Make a new token for each team. The proxy refuses to start when two identities, or an identity and the shared
`proxy.agentToken`, have the same one.

## 2. Add the Identity { #add-the-identity }

The identity goes in the proxy's config, and its token in an environment variable the config reads, so no token is
written in the config.

=== "Config file"

    First keep a copy of the config the proxy runs with now, to go back to:

    ```bash
    sudo cp /etc/prometheus-proxy/proxy.conf /etc/prometheus-proxy/proxy.conf.before-team-b
    ```

    Add the identity, with its token read from a variable:

    ```hocon
    proxy.auth = [
      // ...the identities already there
      {
        name = team-b
        token = ${TEAM_B_TOKEN}
        paths = ["team_b_*"]
      }
    ]
    ```

    Then set `TEAM_B_TOKEN` where the proxy gets its environment, beside the other identities' variables, not only in
    your shell: for example, a file that the proxy's systemd unit names with `EnvironmentFile=`, readable only by root.
    The steps below use `/etc/prometheus-proxy/tokens.env`:

    ```bash
    echo 'TEAM_B_TOKEN=<the token>' | sudo tee -a /etc/prometheus-proxy/tokens.env > /dev/null
    ```

    A container gets its environment when it's created, from `--env-file` or Compose's `env_file:`, so the new variable
    reaches the proxy only once the container is created again, not with `docker restart`.

=== "Helm"

    Put the token in a Secret of its own, in the proxy's namespace:

    ```bash
    kubectl -n monitoring create secret generic proxy-auth-team-b --from-literal=token='<the token>'
    ```

    Then add the identity to the values file the proxy's release was installed with, and its variable, read from that
    Secret. `helm upgrade` replaces `config` and `env` whole, so each keeps every team's entry:

    ```yaml
    # proxy-values.yaml
    config: |
      proxy {
        auth = [
          { name = "team-a", token = ${TEAM_A_TOKEN}, paths = ["team_a_*"] }
          { name = "team-b", token = ${TEAM_B_TOKEN}, paths = ["team_b_*"] }
        ]
      }
    env:
      - name: TEAM_A_TOKEN
        valueFrom: { secretKeyRef: { name: proxy-auth-team-a, key: token } }
      - name: TEAM_B_TOKEN
        valueFrom: { secretKeyRef: { name: proxy-auth-team-b, key: token } }
    ```

    The chart renders `config` into a ConfigMap, which anyone who can read ConfigMaps in the namespace can read, so the
    token stays in the Secret. To keep the whole config in a Secret instead, with the tokens written in it, name that
    Secret in the chart's `existingSecret`.

## 3. Check Before You Restart { #check-before-you-restart }

Make sure that the proxy, once restarted, finds a token for the new identity, and that no other identity has it:

=== "Config file"

    ```bash
    sudo grep -c '^TEAM_B_TOKEN=.' /etc/prometheus-proxy/tokens.env     # 1: set, and not empty
    sudo cut -d= -f2- /etc/prometheus-proxy/tokens.env | sort | uniq -d  # nothing: no two tokens alike
    ```

    The second check covers the tokens in that file; a token set anywhere else, such as `proxy.agentToken` in the
    config, you compare by hand.

=== "Helm"

    ```bash
    kubectl -n monitoring get secret proxy-auth-team-b     # the Secret the env entry names
    helm history prometheus-proxy --namespace monitoring   # the revision to go back to
    ```

    The pod can't start if a Secret or key its environment names is missing, and the chart replaces the proxy's pod by
    stopping the old one first, so check each name in `env` against the Secrets.

## 4. Restart the Proxy { #restart-the-proxy }

Every team's agents lose their connection, reconnect on their own within seconds of the proxy being back (each tries
every `agent.internal.reconnectPauseSecs`, 3 seconds by default), and register their paths again; a scrape that lands
in between fails.

=== "Config file"

    ```bash
    sudo systemctl restart prometheus-proxy
    journalctl -u prometheus-proxy -f       # follow its log
    ```

=== "Helm"

    ```bash
    helm upgrade prometheus-proxy ./charts/prometheus-proxy --namespace monitoring --reuse-values -f proxy-values.yaml
    kubectl -n monitoring logs deploy/prometheus-proxy -f      # follow its log
    ```

The log lists the identities the proxy read, then says it's up:

``` { .text .pp-output .pp-output--ok title="The proxy's log" }
Per-agent auth enabled with identities: team-a, team-b
All Proxy services healthy
```

### If It Doesn't Come Back { #if-it-doesnt-come-back }

A proxy that rejects its config logs why, after `Invalid configuration:`, and exits with status 1. Its supervisor
starts it again with the same config, and it fails the same way, so find the reason in its log:

| The log says | What's wrong |
|:---|:---|
| `Could not resolve substitution to a value: ${TEAM_B_TOKEN}` | The variable isn't in the proxy's environment |
| `proxy.auth identity 'team-b' has an empty token` | The variable is set, but empty |
| `proxy.auth identities share a token: team-a, team-b` | Another identity has the same token, where `legacy-agent-token` is the shared `proxy.agentToken` |
| `Duplicate proxy.auth identity names: team-b` | Another identity has the name |
| `proxy.auth identity 'team-b' has path pattern 'team_b/*', which no path can match` | A pattern has a `/` after its first character |

In Kubernetes, a missing Secret or key stops the pod before the proxy runs, so there's no log: `kubectl -n monitoring
get pods` shows the pod in `CreateContainerConfigError`.

Put the proxy back as it was, and every team's agents reconnect to it. Then correct the change, and make it again from
step 2:

=== "Config file"

    ```bash
    sudo cp /etc/prometheus-proxy/proxy.conf.before-team-b /etc/prometheus-proxy/proxy.conf
    sudo systemctl restart prometheus-proxy
    ```

=== "Helm"

    ```bash
    helm rollback prometheus-proxy --namespace monitoring   # back to the revision before the upgrade
    ```

## 5. Give the Team Its Token { #give-the-team-its-token }

Send the token the way your organization shares secrets. The team's agents present it as `AGENT_TOKEN` (or
`--agent_token`, or `agent.agentToken`), and name their paths with the prefix, as `team_b_orders`, beside the
settings they already have, such as the proxy's address:

=== "Config file"

    The token comes from the agent's environment, through a substitution, so the config holds no token:

    ```hocon
    agent {
      agentToken = ${TEAM_B_TOKEN}
      pathConfigs = [
        { name = "Orders", path = team_b_orders, url = "http://orders.internal:8080/metrics" }
      ]
    }
    ```

=== "Environment"

    `AGENT_TOKEN` takes precedence over the config file's token, and the paths stay in the config file:

    ```bash
    # agent.conf lists the agent's paths, each starting with team_b_
    AGENT_TOKEN='<the token>' java -jar prometheus-agent.jar --config agent.conf
    ```

=== "Helm"

    Put the token in a Secret in the agent's namespace, which the agent's chart reads into `AGENT_TOKEN`:

    ```bash
    kubectl -n team-b create secret generic agent-token --from-literal=token='<the token>'
    ```

    ```yaml
    # agent-values.yaml
    proxy:
      hostname: proxy.example.com:50051
    agentToken:
      existingSecret: agent-token   # its key is token, the chart's default
    config: |
      agent {
        pathConfigs: [
          { name: "Orders", path: team_b_orders, url: "http://orders.team-b.svc.cluster.local:8080/metrics" }
        ]
      }
    ```

Tell the team, too, whether the proxy shows agents' dashboards on its screens page. With `proxy.dashboard.agentScreens`
on, each agent's dashboard, with its paths, target URLs, scrapes, and activity, appears there to everyone who can sign
in to the proxy's dashboard, other teams included, unless the agent sets `agent.dashboard.showOnProxy = false` (see
[The Dashboard on a Shared Proxy](security/index.md#the-dashboard-on-a-shared-proxy)).

## 6. Confirm the Team's Agents Are In { #confirm-the-teams-agents-are-in }

With the proxy's [dashboard](web-dashboard.md) on, three of its views show the team in place:

- **Settings** lists `team-b` and its patterns under Agent authentication.
- **Agents** shows each of the team's agents, with `team-b` as its identity.
- **Paths**, searched with `?q=team-b`, shows the paths the team's agents registered.

A path outside the team's patterns appears in the **Activity** view as `rejected`, with the reason, and on the team's
[agent dashboard](agent-dashboard.md), where it's on, as refused.

With the dashboard off, the proxy's log tells the same. It logs each path it adds, so the team's prefix finds them:

``` { .text .pp-output .pp-output--ok title="The proxy's log" }
Added path /team_b_orders for agentId 12
```

A path outside the team's patterns, and an agent whose token the proxy doesn't know, are logged at WARN:

``` { .text .pp-output title="The proxy's log" }
Agent identity 'team-b' denied registration of path /orders
Refused an agent from 10.0.4.17 (UNAUTHENTICATED): it sent an unknown agent token
```

With the proxy's metrics on, `proxy_path_rejections_total{cause="not_authorized"}` and
`proxy_agent_auth_failures_total{reason="unknown_token"}` count them.

## Taking a Team's Access Away { #taking-a-teams-access-away }

Remove the team's identity, and its entry in `env` in Kubernetes, and restart the proxy, with the same check before and
the same way back. From then on its agents are refused with `UNAUTHENTICATED`, and its paths leave the proxy. Remove
its variable, or delete its Secret, only after the restart, since the config the proxy was running still named it.
