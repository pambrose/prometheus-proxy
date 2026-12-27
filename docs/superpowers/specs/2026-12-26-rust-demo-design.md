# The Rust Demo: Design

Date: 2026-12-26. Status: story and tour parts approved; this document is for review.

The last of the [Embedded Rust Agent](2026-12-25-rust-agent-design.md)'s five pull requests. `demos/go` (#856) is the
model.

## Why

Rust is the only way to embed the agent with no demo. The crate's 0.x releases are meant to find out whether people want
it, so it needs something they can run and watch.

## Story

Three vending machines stand in customers' buildings: a gym, an office, and a station. Each runs a small Rust program
that sells snacks and listens on no port. The operator can't open those buildings' firewalls, and the machines are in
strangers' hands. The second fact is what this demo adds: no demo of an embedded agent shows mutual TLS or failover.

## Goals

- A ninth self-contained demo, `demos/rust`, with a tour, a docs page, a Grafana dashboard, and screenshots, held to the
  specs the other demos are held to.
- `make up` needs Docker alone from the first day: no Rust, no JDK, and no wait for a release or the crate.
- A change to the crate's API that breaks the machine fails CI's `rust` job.

## Not Goals

- What other demos show: an HTTP proxy, native histograms, and a source that panics or hangs (Go), scaling out and an
  agent that can't start (plain Kotlin), a deploy and its rollback (Ktor).
- A certificate for each machine, and revoking one. See [What It Says Plainly](#what-it-says-plainly).
- Publishing the crate. The machine takes the agent from the checkout, so the demo works before and after.

## Tour

About 10 minutes.

| Part | Commands | What it shows |
|:-----|:---------|:--------------|
| 1. A machine with no port (2) | `sockets` | Nothing published, nothing listening, scraped all the same. Its image's size and its memory |
| 2. The machines in Grafana (2) | | Sales, stock left, and cabinet temperature, by site, found through the proxies' service discovery |
| 3. A stolen machine (3) | `thief no-cert`, `thief office` | With the gym's token but no client certificate, the proxy refuses the connection. With both, it connects, and can't have the office's path |
| 4. The proxy goes down (3) | `proxy-stop`, `proxy-start`, `standby-restart` | The machines move to the standby and keep selling, stay there once the primary is back, and return when their connection to the standby ends |

`standby-restart` is new since the parts were approved. An agent goes back to its first proxy only when the connection it
has drops, so showing the return takes something that drops it.

## What Was Checked First

With a throwaway machine against two released 4.11.0 proxies, on 2026-12-26:

- **4.11.0 has all the demo needs of a proxy,** so `make up` runs the released image.
- **A static Linux build runs in an empty image,** TLS included: 6.2 MB, 2.5 MB of memory, stopped in 0.3 seconds.
- **No certificate:** the agent logs `received fatal alert: CertificateRequired`, and the proxy
  `PEER_DID_NOT_RETURN_A_CERTIFICATE`.
- **The gym's credentials on the office's path:** `cause="NOT_AUTHORIZED"`, `Agent identity 'gym' is not authorized to
  register path /office_machine_metrics`. The agent then ends the connection, with nothing to serve, and tries again
  every 3 seconds.
- **Failover:** scraped through the standby 5.6 seconds after the primary stopped, its counter intact. With the primary
  back it stayed on the standby, and returned at once when the standby restarted.

## Approaches

1. **What no embedded demo shows: mutual TLS and failover (chosen).** Every part but the first two is new.
2. **The Go demo's tour, in Rust.** The least work, but a reader of both learns nothing from the second.
3. **A fleet of dozens of machines.** It suits a program this small, but plain Kotlin shows scaling out, and one token a
   site is easier to follow with one machine a site.

## Design

```
 the customers' buildings (network: sites)          |  the operator (network: operator)
 gym-machine     ─┐                                 |
 office-machine  ─┼─ mutual TLS, a token a site ──> proxy :50051          <── prometheus <── grafana
 station-machine ─┘        and, when that's down ─> proxy-standby :50051  <──┘
```

**The machine** is `demos/rust/app`, a Cargo package of its own that takes the agent from the checkout's `rust/` by path.
Its `main` is plain blocking code, with no async in it. The agent runs on a thread of its own, with a tokio runtime to
itself. That answers a Rust developer's likely first question; the Rust Agent page covers programs that use tokio. On a
SIGTERM the machine finishes its sale, and the agent leaves the proxy.

Each site's machine sells two products from 40 slots each, to a customer about every 1.5 seconds, and is refilled when a
product sells out, so its stock draws a sawtooth of about two minutes. It serves one path, `<site>_machine_metrics`, labeled
`site`:

| Series | Labels | |
|:-------|:-------|:--|
| `vending_sales_total` | `product` | Items sold |
| `vending_stock_items` | `product` | Items left |
| `vending_cabinet_celsius` | | The cabinet's temperature |

**Settings** come from the environment: `SITE`; `PROMETHEUS_PROXY`, which lists both proxies in order;
`PROMETHEUS_AGENT_TOKEN`; `PROMETHEUS_PROXY_CERT` and `PROMETHEUS_PROXY_AUTHORITY`; and `CLIENT_CERT_DIR`, the directory
with `client.pem` and `client.key`, which a machine without one leaves unset.

**The proxies** are the stock image twice. The primary's config has an identity for each site, whose token can register
`<site>_*` alone, and mutual TLS. The standby's includes it, as the network demo's does. The screens page is the
standby's, since the tour stops the primary, and lists the primary's dashboard, Grafana, and Prometheus.

**The thief** is the machine's own program with `SITE=office` and the gym's token, as two compose services behind a
profile. `demo.sh` removes it as each scenario ends, on a Ctrl-C or a failure too.

**Prometheus** reads both proxies' service discovery. A target keeps its proxy as its `instance`, as in the network demo,
since for a few seconds after the primary stops Prometheus has a machine's target at both. The dashboard therefore takes
`max by (site)` of a machine's series.

**Ports** are the basics demo's plus 800:

| What | Port | Variable |
|:-----|:-----|:---------|
| The primary's dashboard | 8894 | `RUST_DEMO_DASHBOARD_PORT` |
| The standby's dashboard, and the screens page | 8895 | `RUST_DEMO_STANDBY_DASHBOARD_PORT` |
| The primary's scrape port | 8880 | `RUST_DEMO_PROXY_PORT` |
| The standby's scrape port | 8881 | `RUST_DEMO_STANDBY_PORT` |
| Prometheus | 9890 | `RUST_DEMO_PROMETHEUS_PORT` |
| Grafana | 3800 | `RUST_DEMO_GRAFANA_PORT` |

**Starting order matters.** A machine that starts before the primary answers would settle on the standby. So `demo.sh`
starts the machines only once both proxies answer, and `up` and `reset` both end by sending any machine that's on the
standby home.

**The pinned Rust** moves from `rust/rust-toolchain.toml` to the repository's root, so it covers the machine too. A
`.dockerignore` in `rust/` keeps `rust/target`, 8.8 GB on the maintainer's Mac, out of the machine's build.

## What It Says Plainly

The page and the tour say each of these, since the story invites the wrong conclusion:

- The token decides which paths an agent may have, not the certificate. The proxy takes any certificate its CA signed.
- The gym's thief can still take the gym's path. Removing the site's identity stops it, and takes a proxy restart.
- The demo's certificates are the repository's public test ones, one shared by every machine, and its tokens are in a
  public file. Give each real machine its own certificate and token.

## Tests

The machine's Rust tests run in `make rust-demo-check`, in CI's `rust` job, one of them starting the whole program. The
demo and docs specs in `misc/` cover the rest, most of them finding the new demo by themselves. By hand: the whole tour
at 80 columns, with each claim it prints checked against the dashboards.

## Left to the Builder

Product names, log wording, and the dashboard's layout.
