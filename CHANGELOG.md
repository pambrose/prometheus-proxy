# Changelog

All notable changes to this project are documented in this file.

---

## [Unreleased]

### Features

- An embedded agent for Go programs, the module `github.com/pambrose/prometheus-proxy/go`, which serves a program's
  metrics `http.Handler` through the proxy, with no metrics port. It has failover, TLS, tokens, consolidated mode, and
  native histograms, and takes back a path another agent took once no agent serves it, but not the JVM agent's other
  features. It works with released proxies too. The module is v0, versioned apart from the proxy by `go/v<version>`
  tags, and the coding-agent skill covers it
- An embedded agent for Rust programs, the crate `prometheus-proxy-agent` (`rust/`), with the Go agent's features. A path
  takes a closure that gives a program's metrics, or, with the `prometheus-client` feature, that library's `Registry`,
  whose native histograms go in protobuf. The crate is 0.x, versioned apart from the proxy by `rust/v<version>` tags, and
  the coding-agent skill covers it
- A Go demo, in `demos/go`: three food trucks, Go programs with no HTTP server, each with the Go agent embedded, on a
  network whose only way out is an HTTP proxy, Squid. Its tour, about 12 minutes, shows a truck that listens on no port
  and is scraped all the same, order times stored as native histograms (`histogram`), the agents reconnecting once Squid
  is back (`way-out`, `squid-stop`, `squid-start`), and a metrics handler that panics or hangs while the truck's other
  path answers (`fridge`). `make go-demo-check`, in CI's `go` job, tests the truck against the checkout's agent
- A Rust demo, in `demos/rust`: three vending machines, Rust programs with no HTTP server, each with the Rust agent
  embedded, which connect to a proxy over mutual TLS with a token for each site, and to a standby while that proxy is
  down. Its tour, about 10 minutes, shows a machine that listens on no port and is scraped all the same (`sockets`), a
  thief with the gym's token, refused without the gym's certificate and refused the office's path with it (`thief`), and
  the machines moving to the standby and back (`proxy-stop`, `proxy-start`, `standby-restart`). `make rust-demo-check`,
  in CI's `rust` job, tests the machine against the checkout's agent
- Native histograms reach Prometheus through the proxy: a scrape that asks for protobuf, as a job with
  `scrape_native_histograms: true` has Prometheus do, gets its target's protobuf answer, byte for byte, over HTTP or
  from an in-process registry, once the proxy and the agent are both upgraded. **Such a scrape got text until now, and
  Prometheus usually stores no `_bucket`, `_sum`, or `_count` series for a histogram that has a native form**: set
  `always_scrape_classic_histograms: true` on the job, or `scrape_classic_histograms: true` on Prometheus 2.x, to keep
  those of a histogram that has both forms. Some names and labels change too: from Prometheus 3.4, a Go target's have
  underscores for dots. The release notes list the other settings that make Prometheus ask for protobuf, and how to
  keep a job on text, where nothing changes. A consolidated path, and one whose agent or proxy is older, still answers
  in text. The proxy dashboard's Recent scrapes give each body's size, as Scrape now does, where they gave its
  characters
- A metric filter reads protobuf as well as text, so a filtered path gives the native histograms its filter keeps, byte
  for byte, by the rules and family names of the Prometheus text format. A protobuf body it can't read, one that's cut
  short or in protobuf's text encoding, fails the scrape with a 503. **`agent_filter_lines_dropped_total` counts text
  alone**, as protobuf has no lines: read `agent_filter_bytes_saved_total` for a path whose job scrapes native
  histograms
- A metric filter can name the only query parameters a scrape may send the path's target, in `allowedQueryParams`, an
  empty list for none. A target can answer a parameter in a format, or with names, the filter's rules don't match, such
  as Netdata's `prefix`, and any client of the scrape port can send one. Without the list, any parameter still reaches
  the target but `debug` and those the path's URL sets. The list works with no metric name rules too, such as for
  blackbox_exporter, whose URL can name the host to probe, so a scrape can't change the probe
- The agent can reach its proxy through an HTTP proxy, for a network whose only way out is one, as an HTTP `CONNECT`
  tunnel that carries TLS too, with a login or without: `agent.proxy.httpProxy` names it, or `HTTPS_PROXY`, but for the
  hosts `NO_PROXY` lists and this machine. **An agent with `HTTPS_PROXY` in its environment that connects directly today
  goes through that HTTP proxy after an upgrade**: add the Prometheus Proxy's host to `NO_PROXY` to keep it direct. That
  includes a container whose `HTTPS_PROXY` Docker set from its own config, so `etc/compose/proxy.yml`,
  `bin/docker-agent.sh`, and the docs' Docker examples now set `NO_PROXY` to the proxy's name. One the agent can't use,
  such as a SOCKS proxy's, is ignored with a warning. The JVM's `-Dhttps.proxyHost`, the only way before, now
  documented, still works and takes precedence over `HTTPS_PROXY`. When the HTTP proxy's name has several addresses, the
  agent tries each in turn. Its log says which HTTP proxy it goes through, and why one refused the tunnel; its dashboard
  shows both
- The proxy chart's `agentAppProtocol` sets the agent port's `appProtocol` on both of its Services, unset by default.
  With `tcp`, an Istio mesh passes each agent's connection through, where it put several agents on one and their paths
  went down. The chart's README and the docs site's Kubernetes page cover Linkerd, and gateways that route gRPC, too

### Bug Fixes

- The agent's `Cannot connect to proxy` line, and its dashboard's Connection and Activity views, say why it can't
  connect, such as `Connection refused` or a certificate it doesn't trust, where most causes read
  `StatusException: UNAVAILABLE: io exception`. A log alert that matches `UNAVAILABLE` there has to match the line's
  start instead. When the cause changes, such as a proxy that comes back with a bad certificate, the agent logs it at
  WARN at once, where the repeat went to DEBUG for up to 10 minutes. Connects that by turns time out and are refused are
  a WARN each every 10 minutes, not at every change
- An agent whose proxy's name doesn't resolve, or whose HTTP proxy's doesn't, no longer logs gRPC's warning, with a
  stack trace, at each try, about 1,600 an hour. Its own line says why it can't connect, once and then every 10 minutes.
  The shipped Logback configs set `io.grpc.internal.ManagedChannelImpl` to ERROR, as do the demos whose apps embed the
  agent, and the docs have the setting for other apps, where Logback's levels reach gRPC only with its
  `LevelChangePropagator`
- `--log_level debug` and `trace` show the proxy's line for each request to its scrape port, as
  `proxy.http.requestLoggingEnabled` says. Since 4.10.0, only a Logback config that set Ktor's logger to DEBUG did.
  **The lines' logger is now `io.prometheus.proxy.RequestLog`, so a config that sets `io.ktor.server.Application` for
  them has to name it instead.** The shipped Logback configs no longer set `ktor.application`, to which nothing logs
- The proxy refuses a gRPC message it can't read, such as one that isn't valid protobuf, with `INTERNAL`, and logs it at
  WARN once a minute for each host and identity, and twenty times a minute in all, the rest at DEBUG. No agent of this
  project sends one. The proxy refuses a message larger than the agent port takes, 4 MiB, with `RESOURCE_EXHAUSTED`,
  and the shipped Logback configs leave out gRPC's warning for it
- The proxy and the agent read the files a config includes when it's given by its name alone, as in
  `--config proxy.conf`. They skipped them, as they did those of a file included as `include file("other.conf")`, unless
  the name had a directory. **Settings in such a file start to apply with the upgrade**, tokens and TLS included, and an
  error in one now stops startup. A config from a URL, or given with a directory, already had its includes read
- An include that's skipped is logged: at WARN with the reason when it's there but can't be read, or is a file without a
  `.conf`, `.json`, or `.properties` extension, and at INFO when it isn't there. Nothing said so before. An
  `include required(...)` still fails startup, and an included URL's login is masked
- `Invalid config filename: …` says why, and names the file: no such file, permission denied, or a directory in its
  place, as Docker makes for a bind mount whose file is missing. It named only the config, even when the file that
  couldn't be read was one the config requires
- **A proxy or an agent whose heap runs out ends, with status 3**, for its restart policy to start it again: the Docker
  images, the Helm charts, the Homebrew formulas, and the docs' systemd unit run the JVM with
  `-XX:+ExitOnOutOfMemoryError`. It could go on without serving anything, and not stop when told to. A proxy that ends
  has every agent reconnect, and **a container or service with no restart policy stays stopped**. An embedded agent
  leaves the flag to its app. The docs' Security Model says to keep the scrape port and the dashboards where only
  clients you trust reach them, or behind a reverse proxy that limits a request's headers
- The standalone proxy and agent end with status 1 when a fatal error stops them while they run, once it's logged. They
  ended with 0, which `on-failure` in Docker and systemd takes for a clean stop. A stop by a signal keeps its status,
  and an app that calls `Agent.main`, `Agent.startSyncAgent`, or `Proxy.main` still goes on when its agent or proxy
  fails like that
- An agent with nothing to serve, with no path, no in-process source, and no discovery, warns of it as it starts, as one
  whose settings are outside `agent { }` does. It only logged that it had connected
- **A discovery file with no `paths` key counts as a failed read**, so the agent keeps the paths it last read, and
  warns. It removed every discovered path, without a word, when it read the file while a script was writing it, or with
  the key mistyped. An empty file, or one of comments alone, is one too: a script that emptied it to remove every path
  has to write `paths = []`
- An agent whose read of its discovery file hangs, as on a network mount that doesn't answer, reconnects and stops all
  the same. A read counts as failed after 10 seconds, with a warning, and no other starts until it ends, when its paths
  are used. The next gets twice as long as it took, up to a minute, so a slow mount isn't a warning at every read
- A discovery file with values nested thousands deep fails the read, as any malformed file does. It stopped the agent,
  its static paths with it
- An agent masks the login of a URL that the parse error of a discovery file quotes, one whose password has a space or a
  `/` in it too, in its log and in what it sends the proxy for its relayed dashboard
- The proxy and the agent take an RSA or EC private key in its older form, `BEGIN RSA PRIVATE KEY` or
  `BEGIN EC PRIVATE KEY`, as cert-manager writes one by default, from a file or as PEM. They took only PKCS#8, and
  refused any other as `Input stream does not contain valid private key`. A key they can't use is now named by its
  setting and file, with the reason, such as a passphrase
- The proxy refuses to start with a private key that isn't its certificate's, and names both settings. It started,
  reported itself healthy, and failed every agent's TLS handshake
- An agent gets past an address of its proxy's name that never answers, as a gone host's doesn't, to the next one. Each
  has a third of `agent.grpc.unaryDeadlineSecs` to take the connection, 10 seconds at most, where the first could take
  all 30: with one endpoint the agent connected on its second attempt, and with a failover list, never. An endpoint
  whose host is gone now costs a failover 10 seconds, not 30, and is logged as `connection timed out`, not
  `DEADLINE_EXCEEDED`
- The standalone agent tries the next address of its proxy's name once one has taken 250 ms, and keeps the first
  connection a proxy answers on (gRPC's Happy Eyeballs). A host that took the connection and then said nothing held a
  plaintext agent with one endpoint until that connection closed, though the name's next address had a proxy. An
  embedded agent leaves the setting, `GRPC_PF_USE_HAPPY_EYEBALLS`, to its app
- An agent with one endpoint makes a new connection once two connects in a row have timed out, or once every one has
  failed for a minute. Its every try waited on the connection it had, or failed at once if an earlier one had failed, so
  a host that took it and then said nothing, as one that died just then, or a firewall that answers for one that's down,
  held the agent until that connection closed, even once the proxy was back
- An agent whose first connection ends within milliseconds of registering, as when the proxy restarts just then,
  connects again. With `proxy.dashboard.agentScreens` on, which is off by default, it could wait on the ended connection
  for good, and didn't stop when told to
- `agent_dashboard_relay_failures_total`, and the WARN `Dashboard relay failed`, leave out the end of the agent's
  connection, as the docs say. When a connection broke, the relay often saw it first, and counted a failure of its own
- An agent sends the proxy at most the newest 1,000 entries of its activity feed, all the proxy keeps, where it sent its
  whole feed: with `agent.dashboard.activityLogSize` above 1,000, the rest went for nothing, and a change of over 1,000
  of the newest lines at once was refused, ending the relay's stream until the agent sent its whole state again
- A consolidated path's merged response keeps a body's last line that only ends in `# EOF`, such as a HELP text: the
  merge took any body ending in those characters for OpenMetrics, cut them off, and ended the text-format response with
  an `# EOF` line. Only a last line that is `# EOF` alone ends a body now, for the merge, the choice of the format it
  serves, and Scrape now's summary, which listed `# EOF` for such a body
- A scrape's `Accept` header can't get its target's answer past the path's metric filter, which couldn't read protobuf
  and let it through whole. The agent took protobuf out of the header only as an entry's media type, so the Prometheus
  Java client, which looks for the type anywhere in the header, still found it in another type's parameter, and Spring
  Boot still answered `application/*` with it, denied families included. Prometheus never sends such a header. The agent
  now asks a filtered path's target only for the formats a filter reads, the text ones and protobuf, and its default,
  and filters a protobuf answer whether or not it asked for one
- Nor can the header's `escaping` parameter spell a denied family past the filter's rules, which match a name as the
  target writes it. In 4.11.0 and earlier, a client that reached the scrape port could have the Prometheus Java client
  write `internal_secret_value` as `internal__secret__value` (`dots`), and any target write a dotted name in a form its
  rule didn't cover. The agent now asks a filtered path's target only for `allow-utf-8` or `underscores`, in a header it
  writes afresh from the parameters it knows. **A dotted name still has two spellings**, so its rule has to cover both,
  as `billing[._]secret.*` does. **A Prometheus set to `dots` or `values` escaping gets underscores from a filtered
  path**: change the rules and queries written for those spellings
- Nor can a scrape's `debug` query parameter. The Prometheus Java client's scrape handler answers
  `debug=prometheus-protobuf` with protobuf's debug text, as `text/plain`, in which no deny rule finds a metric's name,
  so a filter with no allow list let every family through. The agent now leaves `debug`, however its name is encoded,
  out of the query it sends a filtered path's target, and logs the URL as sent. A `debug` in the path's configured URL
  stays
- Nor can the header's `charset` parameter. A filter reads text only as UTF-8, so a target that answers in the charset
  it's asked for, as a Spring handler that returns a `String` does, gave every family to a client that asked for
  `utf-16`, whatever the filter. The agent now passes a filtered path's target no `charset` but `utf-8`
- Nor can a scrape override a query parameter the path's configured URL sets, such as Netdata's `format=prometheus`: a
  scrape that added `format=json` got every metric in JSON, which a filter lets through whole. The agent now leaves such
  a parameter out of the query it sends a filtered path's target, even when it's hidden behind an encoded `&`, which
  Netdata splits on, or spelled another way that PHP reads as the same name. **A job whose `params` adds to one in the
  URL, such as `collect[]`, has to set it in only one of the two**
- An in-process source whose scrape times out has 100 ms to stop, once interrupted, before it counts as stuck. It
  counted at once, so a scrape of its path waiting for its turn failed with a 503, `A call to the source that outlasted
  its scrape's timeout hasn't returned`, though the call was ending: every time, for a source that took 50 ms to stop
- An agent tries again after `agent.internal.rejectedPathRetrySecs` (10 seconds) when its first try to take back a path
  fails, whether the path was just freed or the agent just reconnected. It kept the wait it had grown to while another
  agent held the path, up to `rejectedPathRetryMaxSecs` (5 minutes)
- An agent that lost a path to another agent no longer takes it back while that agent serves it, in two cases: when it
  returns from another proxy of its failover list, where it had the path to itself, and when it reconnects after a proxy
  refused to give it the path back for a cause that can't clear, such as `proxy.internal.maxPathsPerAgent`. Prometheus
  then got its metrics, an old version's in a deploy, until it stopped. It now asks for the path as a reclaim until
  every proxy it lost the path at has accepted it
- The proxy also tells an agent that a path it's waiting for is free when an agent of another identity, or consolidated
  agents, held it. It told only agents waiting on one of their identity, so the path came back at the agent's next try,
  up to `agent.internal.rejectedPathRetryMaxSecs` (5 minutes) later. It tells them once the path has been free for the
  new `proxy.internal.freedPathNoticeDelaySecs` (30 seconds by default, 0 for at once), so an agent that restarts, or
  loses its connection, still gets its path back; one of the identity and mode of the agent that left is told at once,
  and a consolidated one as soon as another of its identity registers the path, so that it joins it.
  Of each other identity, the last agent to ask for the path waits, and it isn't told which agent holds the path
- The proxy tells an agent it refused a path it never had once the path is free, after the same delay, and the agent
  asks for it at once, static or discovered, as a reclaim, which the proxy refuses if another agent got it first. An
  agent moved to another identity, its old one still running, is refused so, and registered its paths only at its next
  try, up to 5 minutes after the old one left. An agent from before this release still does
- The proxy lets go of an unfinished chunked result as its scrape ends. An agent that stopped sending partway through
  its results, and kept its stream open, left up to 50 of them a stream in the proxy's memory, outside the in-flight
  result budgets
- `make down` removes the volume its Prometheus kept its data in, for the Ktor, network, nginx, plain Kotlin, and Spring
  Boot demos, which left one behind each time. `docker volume prune` removes those of earlier runs, with every other
  project's unused unnamed volumes
- The demos' `make` targets, and the repository's `make demos-up`, `demos-up-local`, and `demos-down`, work in a clone
  whose path has a space, such as `My Projects`, where all but `make help` failed with `No such file or directory`
- An agent whose connection reaches the proxy's `proxy.grpc.maxConnectionAgeSecs`, which is off by default, connects
  again without first sending its old agent ID on a new connection. The proxy refused that call and counted it in
  `proxy_binding_mismatches_total`, so the shipped `ProxyBindingMismatches` alert fired though nothing was wrong. The
  agent logs one INFO line, where it logged two warnings. Only the agent needs the upgrade
- An agent behind nginx no longer stays connected to nothing. Once nginx retires a connection, after 1,000 calls by
  default, the agent's heartbeats go over a new one while its streams stay on the old one. If that one then died without
  closing, as one a firewall drops does, the heartbeats went on, the agent and the proxy both showed it connected, and
  every scrape timed out, for as long as the operating system took to give the connection up, if it did. An agent now
  connects again once a stream the proxy sends keepalives on has been quiet a minute longer than
  `proxy.internal.streamKeepAliveSecs`: 90 seconds by default, and never with keepalives off or a proxy from 4.6.0 or
  earlier. Only the agent needs the upgrade
- An agent forgets the proxy's refusal of a discovery edit once the edit is undone. Its dashboard went on showing the
  path as refused, though the path still answered scrapes, and the same edit made again wasn't tried
- An agent whose proxy is given with `https://` warns when it has no TLS settings, since the scheme is dropped and the
  agent connects in plaintext
- The agent refuses to start with a proxy address that has more than a host and a port, such as
  `https://proxy.example.com/`, one in a failover list included, and the message says what to write. It dialed port 443
  with TLS, and 80 without, though its log named port 50051. **An agent that connects that way, as through nginx on port
  443, stops at its upgrade until the address is changed** to `proxy.example.com:443`. It refuses a host it could never
  dial, such as `127.1`, wherever it is in the list
- The agent connects to a proxy whose name has an underscore, as a Docker Compose service or a container can have, such
  as `prom_proxy`, or whose last part starts with a digit. It exited with `Invalid host or port`, or, for such a name
  later in a failover list, never got to that proxy. With TLS, it needs `agent.tls.overrideAuthority`, as Java can't
  check a certificate for such a name
- The agent hides a login in a proxy's address, which it doesn't use, and warns of one as it starts
- The standalone agent keeps a container's address for 2 seconds on a Docker network, where the JVM remembered it for
  30, so it soon follows one that's redeployed. Docker gives a new container the lowest address that's free, so
  containers redeployed together could trade theirs, and the agent then served one app's metrics on another's path, with
  nothing logged. A target's name with a dot in it, as one outside Docker has, keeps its address for 30 seconds still,
  since Docker asks the machine's DNS server for it. A time set for the JVM is kept, and nothing changes outside Docker
  or for an embedded agent
- An embedded agent connects from an app packed into one JAR whose `META-INF/services` files weren't merged, as Shadow
  and Maven Shade don't by default. gRPC then had no DNS resolver or no `pick_first` load balancer, so the agent logged
  `Address types of NameResolver 'unix'` or `Could not find policy 'pick_first'`, and never connected. The app's gRPC
  keeps the resolvers and load balancers it has
- An agent with many paths connects sooner over a slow link, since it registers up to 16 at once, static or discovered,
  where it waited for the proxy's answer to each before the next. With a 40 ms round trip, 1,000 paths take 3 seconds in
  place of 45. When an agent has more paths than one of the proxy's limits allows, which of them are refused can now
  change from one connect to the next. **Behind an nginx whose `keepalive_requests` is below 16**, not the default
  1,000, an agent with many paths can no longer connect: raise it. The JVM agent also takes paths back from an agent
  that left, and unregisters those gone from its discovery file, 16 at a time. Only the agent needs the upgrade
- An agent keeps its connection while a slow link still takes a scrape's result. Heartbeats wait behind the result, and
  three that got no answer in time had the agent drop the connection, and fail the scrape, though chunks of it still
  went out. A result of 2.3 MB gzipped now gets through at 100 KB/s. Below about 50 KB/s, a result of over 1 MiB gzipped
  can still end the connection
- An agent counts a scrape's wait for its turn toward Prometheus's timeout, and answers one that has run out of time as
  it waited with a 408, without asking its target. It fetched for scrapes Prometheus had given up on, one after another,
  so at the defaults two targets that never answered, scraped every 15 seconds, had every other path of the agent fail
  too. Its queue now has room for 1,000 scrapes, not 50, since the wait of one it hasn't read yet can't be counted. Only
  the agent needs the upgrade
- A consolidated path answers with its other agents' metrics when one agent, or its target, never answers. The proxy
  waited for that one until Prometheus had given up, so at the default timeouts the path lost every agent's. It now
  stops waiting just before Prometheus does, and gives each agent half a second less than Prometheus's timeout, or a
  fifth less of one under two and a half seconds. **The series of a consolidated path's target that takes nearly the
  whole `scrape_timeout` now go missing**, though the path's scrape succeeds with the other agents': raise the timeout.
  And the path's `up` stays 1 while one of its targets hangs, so alert on `proxy_scrape_requests_total`'s
  `upstream_timed_out` and `timed_out` instead. Only the proxy needs the upgrade
- A consolidated path leaves out a web page or JSON that one agent's target answers with, such as a login page, where it
  merged it and Prometheus could read none of the path's metrics. An answer counts as one by its content type, HTML,
  XML, or JSON, and its first character, so metrics sent as `text/html` are still merged. The proxy logs a WARN that
  names the agent, and the scrape fails when no other agent's answer can be served. **The path's `up` now stays 1 while
  one of its targets answers so**, so alert on `proxy_scrape_requests_total`'s `invalid_response` instead. A path with
  one agent is unchanged
- A consolidated path also leaves out an OpenMetrics answer without its last line, `# EOF`, in the same way. The merge
  ended with that line if any agent's answer did, so Prometheus took one that was cut short for whole, and could store
  the number it was cut in. **The series of a target that never sends the line now go missing from a path several agents
  serve**: have it send the line, or serve the text format
- Service discovery lists a consolidated path's agents, in `agentName` and `hostName`, by name and then host, not in the
  order they registered, which changed as one reconnected and started new series for the whole path. **The labels of a
  path listed in another order change once**
- A consolidated path whose agents' bodies pass `maxUnzippedContentSizeMBytes` together keeps those that fit. Unzipped
  at once, each took room from the others, so a scrape could lose them all. They're now unzipped one at a time
- `scrapeRequestBacklogUnhealthySize`, the proxy's or the agent's, can be above 1,073,741,823. Twice such a value
  overflowed, so the proxy answered every scrape with a 503, and the agent could never connect
- The proxy waits for a scrape at most a second longer than its client said it would, and then counts it as `timed_out`.
  Behind a reverse proxy through which the proxy can't see a client hang up, as nginx before 1.29.7 is by default, a
  scrape Prometheus had given up on kept its place among those in flight for up to 90 seconds, so an agent that stopped
  responding, with a few hundred paths, could have other agents' scrapes answered 503
- A client that hangs up on a scrape, as Prometheus does at its timeout, leaves one line in the proxy's log, at DEBUG,
  where Ktor logged an ERROR with a stack trace each time, unless `proxy.http.requestLoggingEnabled` was off. One that
  leaves partway through a compressed response no longer logs a WARN. A real failure as the client leaves is now logged
  for what it is, where the log gave only the client's leaving
- The Helm charts' pods no longer run out of memory at their defaults. The heap could take 75% of the 512Mi limit, which
  left too little for the rest of the JVM, so a pod was killed (`OOMKilled`) once its heap had filled, as with bodies of
  a few megabytes. Both charts' limit is now 768Mi, half of it for the heap, which stays at 384 MiB, and the proxy's
  memory request is 512Mi, from 256Mi. **`helm upgrade --reuse-values` keeps the old limit**, and **a limit set without
  `javaToolOptions` now gives a smaller heap**: raise it by half to keep the heap. **With a limit below 512Mi for the
  proxy, the upgrade fails unless `resources.requests.memory` is set to no more than it**
- The proxy chart's ServiceMonitor gives each path's series a `metrics_path` label. The series of two paths had the same
  labels, `up` included, so Prometheus stored them as one, and the rates of a counter both had came out far too high.
  **Every series scraped through `serviceMonitor.paths` starts again as the chart is upgraded**
- The proxy chart installs with `agentService.enabled` under a release name of 40 characters or more, where the agents'
  Service got a name longer than the 63 characters Kubernetes allows. What comes before its `-agents` is cut to fit
- The proxy chart refuses to render with `tls.caFile` but no `tls.secretName`, and the agent chart with only one of
  `tls.certFile` and `tls.keyFile`, or with both but no `tls.secretName`, where its agent connected without TLS. The
  message names the value that's missing
- A Kubernetes Service named `proxy`, `agent`, `dashboard`, `metrics`, or `admin` no longer keeps the proxy or an agent,
  embedded ones included, from starting in its namespace. Kubernetes gives each pod there an address such as
  `METRICS_PORT=tcp://10.96.31.119:80`, which they refused as no port number. They now ignore such a value in their five
  port variables, with a line in the log, and still refuse any other that isn't a number. The Kubernetes page's pods set
  `enableServiceLinks: false`, and the charts' set the variables themselves
- The agent's and the proxy's log lines for a path another agent took over say that consolidated agents need a label
  that tells their series apart, too. With `agent.consolidated = true` alone, as they advised, Prometheus drops the
  second agent's series as duplicates
- The agent chart's README and install notes say to add a discovery target to `discovery.targets` in the values, or to a
  ConfigMap of your own, where they said to edit the one the chart makes: the next `helm upgrade` undid the edit without
  a word, or, with Helm 4 and a release it had installed, failed on it
- With its transport filter on, the default, the proxy serves one agent on a connection: it takes a call there only with
  the auth identity the connection's agent uses, scrape results included, and refuses a second agent's registration, by
  identity or launch, until the first has left. The reason, in both logs, names the setting to change, and
  `proxy_agent_connect_refusals_total` counts it as `shared_connection`. **Behind Envoy, Caddy, an HTTP/2 ingress, or a
  service mesh's sidecars, which put several agents on one connection, set `transportFilterDisabled` on the proxy and
  its agents**, as behind nginx. Agents that connect directly, through a TCP load balancer, or through nginx see no
  change. The docs named only nginx as needing the filter off
- An agent gets back in over a connection a reverse proxy kept open, with the transport filter on. Once the proxy had
  evicted the connection's agent, it refused every registration there as `Invalid agentId` until the connection closed.
  A connect now gets a new agent ID once the connection's last agent has left or been evicted, and an agent that
  registers again there gets its scrape requests and path notices on its new streams alone
- The proxy counts agent IDs up from a random number each time it starts, where it started at 1, so an ID from before a
  restart no longer names another agent after it. An ID has 15 or 16 digits
- An app with an optional embedded agent no longer exits at startup over a library too old for the agent. A Maven app
  that listed MySQL's driver, or imported Google Cloud's BOM, got a protobuf-java older than 4.36.2, which the agent's
  gRPC messages refused, once a proxy was set, as did a Spring Boot 4.1.0 or 4.1.1 app. The messages are now generated
  with protoc 4.31.1 and run on any protobuf-java from that version on, and the POM still gives 4.36.2. The agent checks
  protobuf-java and Netty too as it starts, and `startIfConfigured()`, the Ktor plugin, and the starter log a
  `LinkageError` as they do any failed start, and leave the agent off. **With a Netty too old for it, as Spring Boot
  4.0.7 and earlier set, or a library listed before the agent can bring, such as Lettuce 6 or Redisson 3, the agent
  started and never connected, and now refuses to start**: set `netty.version`, or import Netty's BOM, at 4.2.22.Final
- An embedded agent's POM names every gRPC module and `netty-codec`. In a Maven app that listed the agent after a
  library built on gRPC, such as Firebase's Admin SDK, the two came at different versions, and the library's calls
  failed, even with no proxy set. So did the requests of the AWS SDK's async clients, which are on Netty 4.1. A library
  that names some of Netty's modules itself, as Lettuce 6 does, still needs Netty's BOM in the app's POM
- An embedded agent's POM gives `kotlin-reflect` 2.2.21, which runs on an older `kotlin-stdlib`. In a Maven app that
  listed OkHttp 5, Retrofit 3, or Javalin 7 before the agent, 2.5.0 ended the app at its first call to the agent, with a
  proxy or without, and failed a tagged OkHttp request. **A Maven app that needs a later `kotlin-reflect` has to declare
  it**
- An embedded agent, with the Ktor plugin or without it, raises every Ktor module of a Gradle app to its version,
  through Ktor's BOM. Only those the agent uses were raised, and an app on an older Ktor could fail as it started, or,
  on Ktor 3.2 or 3.3 with `ktor-server-metrics-micrometer`, answer each request to a route with a 500
- The library holds the two htmx files its dashboards serve, in place of a dependency on htmx's WebJar. An app that
  served another version of that WebJar lost its own scripts, or the agent's dashboard did and never updated. **An app
  that got `org.webjars.npm:htmx.org` through the agent has to declare it**
- The certificate of an HTTPS target must name the host in the target's URL in its `subjectAltName`, as Prometheus
  requires of a target it scrapes itself: a host name for a host name, and an IP address for an address. **A target
  whose certificate has only a common name, as `keytool` and `openssl req -x509` make by default, or only names of the
  other kind, now fails with a 503.** The agent's log, and the scrape's reason, say what the URL needs and what the
  certificate names: put one of its names in the URL, or give the target a certificate with the name, by the commands in
  the release notes. `--trust_all_x509` still takes one with only a common name
- An HTTPS target given by its IPv4 address has its certificate checked against that address, not the address's reverse
  DNS name. One whose certificate named the address and a host was refused where reverse DNS gave the address another
  name, and each scrape waited 10 seconds for a DNS server that didn't answer. **The certificate has to name the
  address, even if it names the host that reverse DNS gives for it**: add the address, or put the host name in the URL.
  With `--trust_all_x509`, one that names only other addresses is refused. The agent asks for the certificate by the
  address too, so a target that picks it by the reverse DNS name needs its host name in the URL. An address the agent
  dials is no longer looked up. An IPv6 address still is, and one behind the JVM's `-Dhttps.proxyHost`, so give such a
  target a host name
- The agent goes on to the next address of a target's name when one takes no connection. Together they have the 5
  seconds to connect that the first had, and after a host that's gone, the next scrapes start with the address that
  answered. It tried only the first, so `http://localhost:8000` didn't reach an app that listens on `::1` alone, as
  Node's servers and the Prometheus Python client's do when given `localhost`. A target whose name doesn't resolve is
  now logged as `UnknownHostException`, with the name, where it was `UnresolvedAddressException`
- A user name alone in a target's URL, as in `http://token@host/metrics`, is sent as a login with an empty password. The
  agent sent none, and the target answered 401
- The proxy and the agent drop a line break at the end of an agent token, as one read from a file has, so the token
  works with it or without it. **Upgrade both sides**, or take the line break out of the token: a 4.11.0 agent can't
  connect with one, nor any agent to a 4.11.0 proxy whose token has one. Any other character a gRPC header can't carry,
  such as a tab or an accented letter, now stops startup, with the setting named and the token left out, and so does a
  token of line breaks alone on the proxy
- A login in a target's URL is masked whole with a `/`, `?`, `#`, or `\` in it that should have been percent-encoded,
  and in a URL with no scheme, or with more or fewer slashes than two, in the log, on both dashboards, and in what the
  Spring Boot starter shows. The proxy masks it in an older agent's scrape results and relayed dashboard too. Where the
  HTTP client can't read all of such a login, the failure now says to percent-encode it. One that begins as a host does,
  such as `ops:80/…`, can't be told from one, and is still shown, so percent-encode a login
- The agent gives its HTTP client a target's URL without the login, which it still sends as Basic Auth, so the client's
  log lines don't have a percent-encoded login at any level, and an HTTP proxy of the JVM's (`-Dhttp.proxyHost`) gets
  it only in the request's `Authorization` header, no longer in a plain HTTP target's URL too. **A target whose login
  has a character Java refuses in a URL, such as a space or a `|`, is now scraped through that HTTP proxy**, as others
  are, where the agent went past it
- The settings the Spring Boot starter and the Ktor plugin log as they start the agent, `EmbeddedAgentConfig`'s
  `toString()`, show the value of a key that isn't one of the agent's, such as a misspelled one, only as set or not.
  They mask a secret under a key of the agent's in another spelling too, such as `agent-token`, and a login in a URL
  whatever setting holds it
- An empty list in the Spring Boot starter's `settings`, such as the `metricNameAllow: []` that a filter which only
  denies has to have, no longer keeps the agent off. Spring Boot reads it as an empty string, which `setting()` now
  takes for a list
- A `zipkin.sampleRate` between 0 and 1 applies to every path alike: each trace is decided at random. The decisions went
  through the same hundred answers again and again, so of paths scraped in the same order each time, some were never
  traced, and others were at several times the rate. A rate that isn't a whole percent is no longer cut to one: 0.015
  kept 1%
- The proxy and the agent refuse to start with an empty `internal.zipkin.serviceName` while tracing is on. They started,
  but no agent could connect to such a proxy, and such an agent never connected
- The error for an option the proxy or the agent doesn't know, such as one with its value after an equals sign, as
  `--port=8080`, names the option without the value or a stack trace, and says that the two are separate arguments. An
  argument that's neither an option nor an option's value isn't shown: the error says where it is. `--usage` leaves out
  the values given with `-D`
- The proxy logs why it refused to unregister a path at INFO once a minute for each agent, and the repeats at DEBUG. A
  path that one agent adds and removes over and over is logged at INFO for its first 20 changes within a minute, and
  then at DEBUG until the minute is over
- The proxy's `/debug` page shows each path's target URL, source, and labels escaped, so a path's entry is one line
- A click on a dashboard's row, button, or link isn't lost when an update lands in the middle of it. Each update
  replaced the list or the table, and a browser drops a click whose row goes between the press and the release. The
  update now changes the rows in place, which is quicker too for a long table few of whose rows changed
- A dashboard's page says `reconnecting…` within 15 seconds when what serves it stops answering without closing the
  connection, as a frozen process, a lost host, or a dropped network does, one shown again meanwhile included. It said
  `live`, over figures that no longer changed, until the browser gave up on the connection, which can take minutes. A
  page whose connection alone was dropped, as by a firewall, now opens another
- The screens page shows the relayed agents' tabs down while the proxy doesn't answer. Their dots stayed green. Behind a
  reverse proxy, which answers for a screen that's down, so did the tab of the proxy and of each tool served at the
  page's own address. A 502 or above from that address now marks a screen down: give a tool there that answers a `HEAD`
  so while it works a `probe`
- An agent's tab on the screens page that's first opened while the proxy is down loads the agent's page once the proxy
  is back. It kept the browser's error page, or the reverse proxy's, until the whole page was reloaded
- The proxy's pane on the screens page keeps the agent or path the reader selected when the proxy comes back. It was
  reloaded, which lost it
- On the screens page, a new agent doesn't take over the tab of a gone one whose name only looks the same in a link, as
  `web_1` and `web.1`, or `名古屋-1` and `東京-1`, do. And a restarted agent whose name has no letter a to z and no
  digit, such as `京都`, takes its tab back, where it got another each time
- A dashboard page past `proxy.dashboard.maxSessions`, or the agent's, says `reconnecting…` until there's room for it,
  and the log has a warning that names the setting. It went between `live` and `reconnecting…` twice a second, and
  nothing said why. Its WebSocket is refused with a 503, where it was opened and then closed with code 1013
- A consolidated path's row on the Paths view is about one agent, the first whose last scrape failed, or else the first.
  It gave the first agent's name and target beside the last one's result, so one agent's failure showed under another's
  name, or not at all, and the count of failing paths and **Problems only** missed it. A link's `{agent}` is the agent
  the row names
- A link to an agent on the proxy's dashboard lasts as long as the agent's process, through a reconnect or a restart of
  the proxy. It held the number of the agent's connection, so it then named no agent, or another one
- The proxy dashboard's Agents view draws the first 500 of an agent's paths, says how many it has, and points to the
  Paths view's search for the rest. It sent every path every 2 seconds, so with thousands of them, a page on a slow link
  lost its connection after about a minute, again and again
- A dashboard viewer whose laptop sleeps, or whose network drops, no longer leaves an ERROR, `Websocket handler failed`,
  with a stack trace in the proxy's or the agent's log
- The proxy logs each Scrape now from its dashboard at INFO, with the browser's address and the result, as the agent
  does for its dashboard. Only the Activity view had it, which a restart empties
- The proxy dashboard's Settings view shows the limits on the memory that paths may hold, `proxy.internal.maxPathMBytes`
  and `maxPathMBytesPerIdentity`, as the proxy worked them out
- Three texts on the dashboards: the agent's column guide says a path's scrapes run from the oldest on the left, where
  it said newest first; the proxy's **Problems only**, with nothing to show, says that no path's last scrape failed,
  where it said that every one succeeded, scraped or not; and the agent's Connection view and `/debug` say that a
  skipped discovery entry has no single-segment path and URL, where they said that it was missing one
- A path's metric filter covers text that isn't valid UTF-8 too, such as a body with one Latin-1 character in a label.
  The agent reads it as the proxy does, with U+FFFD in place of each part that isn't, drops what the rules drop, and
  logs a warning once. **With only a `metricNameAllow` list, such a body now gives only the families the list names.**
  `agent_filter_fail_open_total` no longer counts one, so its `invalid_utf8` reason is gone. A gzipped body that a
  target serves as text, without saying that it's gzipped, was never readable, and now fails a filtered path's scrape
  with a 503
- The agent unzips the body of a target that gzips its answer unasked, as nginx does with `gzip_static always`, before
  it filters it. It passed the gzipped bytes on as text, so the path was always down, with nothing in the log. Unzipped,
  the body can be up to `agent.http.maxContentLengthMBytes`, past which the scrape fails with a 413. A body in an
  encoding the agent can't undo fails with a 503, and the agent's log names the encoding. Plain text that a target only
  marks with an encoding is served as before
- The proxy reads an agent's gzipped result to its end, and fails the scrape with a 502 when any part of it is damaged.
  It took damage after a whole gzip member for the result's end, and served only what came before. No agent of this
  project sends such a result
- The proxy answers a `HEAD` of a path that has an agent with a 405 and `Allow: GET`, and scrapes nothing for it, where
  it said that the path wasn't there. A `HEAD` of any other path is still a 404, now without the text after its headers,
  which HTTP doesn't allow. The service discovery path's 405 names `GET` too
- The proxy serves a target's metrics as UTF-8 whatever charset the target names, as the metrics formats require and
  Prometheus reads them. Text marked `us-ascii` had `?` in place of each character that isn't ASCII, text marked
  ISO-8859-1 or windows-1252 came out in bytes Prometheus refuses, and a charset Java doesn't know took the path down
- A `PrometheusRegistry` an embedded agent serves in-process obeys the Prometheus Java client's
  `io.prometheus.exporter.filter` settings, as the client's own HTTP server does, where the agent served every metric.
  **An app that sets them for that server no longer gives Prometheus the metrics they exclude through the agent
  either.** The path `agentMetricsAt` gives the agent's own metrics doesn't follow them
- A scrape's `name[]` parameters find the metrics of an in-process registry as the Prometheus Java client's own HTTP
  server does: by the name of any of their series, such as `sales_total` for a counter declared as `sales`, or
  `latency_seconds_count` for a histogram. The agent took only the name as declared, and answered with nothing for the
  others. **As on that server, a name now also brings each metric whose name it starts with**, so a job that asks only
  for `http_server_requests_seconds_max`, which Micrometer keeps beside a timer, gets the timer's histogram too
- The proxy counts a `GET` of a path no agent can have, with a `/` in it or at its end, such as `/app/metrics`, as
  `invalid_path` in `proxy_scrape_requests_total`, logs it, and shows it on `/debug`, as it does an unknown path of one
  segment. It answered a 404 that nothing showed, so a wrong `metrics_path` left no sign at the proxy. A `GET` of `/`,
  as a load balancer makes, counts as `missing_path`, which the `ProxyScrapeSuccessRateLow` alert and the proxy
  dashboard's Scrape Success Rate, Total Errors, Scrape Success vs Error Rate, and Error Breakdown by Type panels now
  leave out. **Load `grafana/alerts.yml` again with the upgrade, or a load balancer's requests can set the old alert
  off**
- `agent_scrape_backlog_size`, the agent's dashboard, and its `/healthcheck` count only the scrape requests that wait,
  not the scrapes that run. With `agent.http.maxConcurrentClients` at 25 or more, slow targets alone could make an agent
  unhealthy, and so take its pod out of readiness, with no scrape waiting. A connection that ends leaves none counted
- `proxy_agent_connection_duration_seconds` has its series for every `reason` at zero from the start, so the first agent
  to leave shows in the Connection Age P50/P90 by Reason panel, which missed it. The panel's queries now end in `>= 0`,
  which leaves out a reason no agent left for
- The `ProxyPathRejections` alert fires for a path the proxy keeps refusing an agent. It needed a refusal in every 5
  minutes, and an agent soon asks only every 5 minutes, so it fired by chance or never. It now takes half an hour, not
  15 minutes, and leaves out the few refusals of a deploy, whose old version asks for its paths until it stops. A new
  rule, `ProxyPathNotRetried`, warns at once of a path refused for a cause that can't clear, such as one the agent's
  token doesn't allow, which the agent asks for once a connection. `ProxyAgentConnectRefusals` looks at each proxy by
  itself, so its alerts have `job` and `instance` labels, and leaves out the one connect a Go or Rust agent has refused
  as it finds out that the proxy's transport filter is off
- The `ProxyScrapeLatencyHigh` alert fires above 2.5 seconds, where one of the histogram's buckets ends, not 2. Between
  the ends of a bucket the P99 is an estimate, so scrapes of just over a second could set it off
- The alerts and the proxy dashboard's panels on the path, agent, and memory limits no longer fail while another agent
  takes over the path that serves the proxy's metrics, when Prometheus found two limits for one proxy
- The `ProxyBacklogGrowing` alert is gone. The proxy's backlog and queue wait stay near zero however busy an agent is,
  since a request waits for its turn in the agent, so nothing in ordinary use could fire it. The docs and the proxy
  dashboard read a busy agent off them, and now say where to look:
  [A Busy Agent](https://prometheus-proxy.com/monitoring/#a-busy-agent)
- An agent auth identity named `none` no longer fails the proxy's whole metrics page while an agent connects.
  `proxy_identity_agents` had two samples labeled `none`, its and that of the agents with no identity yet, which are now
  added up

### Documentation

- The Security and Agent Configuration pages say what a target's certificate must name, with the commands to make one,
  and what the agent can't do for a target: show it a client certificate, or pass on any header of a job's but
  `Authorization`
- Troubleshooting says why a target can be up directly and down through the agent when its HTTP/1.1 answer has neither a
  length nor `Connection: close`, and gives three ways to fix it
- The docs say what a target that never answers counts as at the default timeouts: `client_cancelled`, since Prometheus
  hangs up at 10 seconds and the agent stops at 15. They said `upstream_timed_out`, which it is only with
  `agent.scrapeTimeoutSecs` below Prometheus's `scrape_timeout`, or on a consolidated path
- The Embedded Agent page has a section on an app that uses the agent's libraries itself: the BOMs a Maven app imports
  for Micrometer 1.16 or older, for gRPC, for a library on an older Netty, and for an old `kotlin-stdlib`, and how an
  app on Jetty 11 or older leaves the agent's Jetty out. The Maven tabs import the Prometheus client's BOM, without
  which adding the agent broke such a Micrometer. The Spring Boot Starter page gives the third property Spring Boot
  4.0.7 and earlier need, `netty.version`
- Add the December 27, 2026 code review of the changes since 4.11.0 (`docs/CODE_REVIEW_DECEMBER_27_2026.md`): 33
  findings (1 high, 12 medium, 20 low), each with a status, and an 11-step fix plan in waves. The December 16 code
  review moves to `docs/archive/`, since each of its findings is resolved
- The service discovery job on the Prometheus Service Discovery page, and in the coding-agent skill, keeps each target's
  path as a `metrics_path` label. Without it, two paths of one agent whose labels are the same wrote to one series, with
  no error, so their rates and `up` were wrong. The Proxy Dashboard page's job had named the label `path`, which renames
  an app's `path` label to `exported_path`
- The docs say that a path found through service discovery has no `up`, not 0, once its agent has gone, and give an
  alert that fires all the same, `absent(up{metrics_path="/my_app_metrics"} == 1)`
- The Service Discovery page shows how to drop the `agentName` and `hostName` labels for a consolidated path, whose
  series start again each time an agent joins or leaves it
- The docs say that a program that holds to every rule of the text format, as Telegraf does, can't read a path several
  consolidated agents serve, and needs a separate path for each
- The Running in Production page's job for a pair of proxies names a `metrics_path`, without which it got 404s from
  both, and gives its series one `instance` only where that's a proxy's address, so one that comes with the metrics
  stays
- The Cloud Platforms page has an app give its metrics a label for each instance. Without one, when a deploy fails and
  the old version's agent takes the path back, or two proxies each serve a different version, `rate()` and `increase()`
  count the old version's total as new events
- The Ktor demo's coffee shop puts its version on every metric, as a `version` label, so rolling a deploy back no longer
  makes its graphs of orders jump. Its series start again
- The nginx demo says what agent-current gives as the reason it was cut off under the 20-second timeouts: usually
  `RST_STREAM closed stream`, and now and then the 504 it was said always to be
- The Kubernetes page says how to scrape an app with several pods, and the pages that point an agent at a Kubernetes
  Service say that a path's `url` has to reach one instance: a Service sends each scrape to any one of its pods, whose
  counters Prometheus then takes for one series
- The agent chart's README gives how long an agent's paths are gone when its node is lost, almost six minutes, and the
  tolerations that cut it to about 80 seconds. A second replica is hardly quicker
- Scaling & Sizing gives the container's memory for each heap, twice the heap
- The Kubernetes page mounts the discovery ConfigMap as a directory. Mounted with `subPath`, as the page mounts the main
  config, it never updates in a running pod, so an added target was never scraped
- The TLS Setup and Kubernetes pages say that the proxy and the agents read their certificates only at startup, so a
  renewed one needs a restart
- The Embedded Agent page has a section on an app with several replicas, of which only one is scraped at a path they
  share, and the Spring Boot Starter and Ktor Plugin pages link to it. The Kubernetes page gives each cluster's agent
  separate paths
- The Cloud Platforms, Kubernetes, and Running in Production pages say that in a deploy, a new version's agent takes the
  path before the app is ready for traffic, so the version still serving goes unscraped until then, or for as long as
  the deploy is stalled, and how to scrape both
- The Running in Production page has the Prometheus Operator's form of a pair of proxies, a `ScrapeConfig` for each
  path. Through the chart's ServiceMonitors, an app's series changed at each failover, and the page's alert never fired
- The Running in Production page gives the `ProxyNoAgentsConnected` and `ProxyScrapeSuccessRateLow` alerts in a form for
  a high-availability pair. The rules in `grafana/alerts.yml` fire for its standby all the time, as they now say.
  `make check-rules` tests both
- The Troubleshooting page has the refusals agents log behind nginx or an nginx ingress with the transport filter on,
  and the Monitoring and Grafana pages say that they raise `proxy_binding_mismatches_total` with no attack behind them
- The dashboards' pages say that the count of problems in a background tab's title is as of when the tab was last in
  view. They said such a tab still shows when something is wrong, but a hidden tab gets no updates

### Build & Tooling

- Test runs in two checkouts on one machine take turns, where they bound the same ports and failed each other's specs:
  each `Test` task holds a lock the checkouts share, and one that waits names the run it waits for
- The repository owner's own pull requests into `develop` skip CI's slow jobs, `build`, `tla`, `go`, `consumer-check`,
  `container-tests`, and `helm-smoke`, whose checks run locally before each commit instead (`AGENTS.md`), and the scan
  of the images for vulnerabilities. They run on every push to `develop`, which a release requires, and on everyone
  else's pull requests, Dependabot's included
- The daily Actions Cleanup workflow leaves skipped runs alone. Since the Claude Code workflow went, the only ones left
  were `Container Tests`' on the repository owner's own pull requests, whose required checks went with them, so a pull
  request left open overnight couldn't merge until something was pushed to it
- Every push to `develop` or `master` has its CI, container tests, scans, and docs build run to the end. GitHub
  cancelled a run still waiting when a newer push came, and a TLA+ change in it missed the full check
- `make pre-merge` runs, on demand, every job those pull requests skip, on the working tree: `make ci`,
  `make container-tests`, and the new `make helm-smoke`, which installs the charts into a kind cluster of its own and
  scrapes through them
- `docs/AGENT_PROTOCOL.md` says what an agent has to do to work with the proxy, for one in any language, and
  `AgentConformanceTest` checks one against a real proxy: the JVM's in the build, and the Go and Rust agents with
  `make go-conformance` and `make rust-conformance`, in CI's new `go` and `rust` jobs
- A demo's `NEEDS_RELEASE_AFTER` older than the last release without a series the demo names fails the tests, where the
  Rust demo's would have had `make up` run releases without one. The tests date a series by the changelog, so they also
  fail until it names a new one
- The three agents' tests read what `NO_PROXY` covers from one table, `go/agent/testdata/no_proxy.txt`
- `make go-release` and `make rust-release` publish the Go and Rust agents, once their job has passed for the commit.
  `make release-check` fails until each is published, or once it has changed since
- `make release` publishes only the commit `make release-check` passed, with nothing changed, and names it when it asks
  whether to go on. A branch switched or a file edited while the tests ran, or before a stopped release was finished,
  would have gone out as the release. Now `make publish-maven-central`, `make docker-push`, `make release-tag`, and
  `make github-release` each fail on it, and say how to go on
- `make release-check` fails while the README's New Features section still announces the previous release
- `make helm-lint` checks that the proxy chart's agent Service keeps to a name's 63 characters, that each path of its
  ServiceMonitor has a `metrics_path` label, that `agentAppProtocol` reaches both Services, and that neither chart
  renders half of a TLS config, or the agent's a client certificate without its Secret. `HelmChartsTest` checks the
  charts' memory defaults, what the docs say of them, and the charts' links to the docs site
- `make docker-push` creates its `buildx` builder on the Docker VM's host network. On Docker Desktop, large uploads from
  a container on the default bridge failed in tests where the same uploads from the host network passed. An existing
  `buildx` builder is used as it is
- Fix a flaky `ProxyHttpConfigTest` case, "the call log should log a scrape and another request at DEBUG": Ktor's
  client closed each connection as it read the response, which could cancel the call before its line was written, so
  the requests send `Connection: close`
- Lean 4 proofs, in `specs/lean`, for every input: that the matcher for `proxy.auth` path globs follows the glob rules,
  in at most (path length + 1) × (glob length + 1) steps; that a dashboard's client address is the peer's or one a chain
  of listed proxies vouches for, and a trusted range holds only its block; that the relayed dashboard's messages hold
  every row and each fits, in the fewest messages; that the proxy's copy of a relayed activity feed is the agent's, and
  no change of it is refused; that the path map's waiting index stays exact and each identity is charged what its
  waiting lists hold; that a login sends a browser only to a page of the site; that a consolidated path's merged
  response loses no text and keeps at most one `# EOF` line, at its end; that the startup check of `proxy.auth` path
  patterns refuses exactly those no path the proxy accepts can match, and an identity may register exactly the paths its
  patterns match; that the warnings throttle passes at most its cap's keys a window, and twice that, less one, within any
  minute; that the dashboards' login limit lets at most its number of wrong logins through in any minute, taken one at a
  time and known addresses' aside, and never refuses an address that logged in of late for others' wrong ones; that a
  relayed dashboard's path rows are the agent's, or its page says some are missing; that a metric filter keeps whole
  lines, in order, and a family's lines together; and that the proxy's path counts and what registrations charge the
  path budgets match its path map, whatever registers, unregisters, or disconnects. `make lean-checks` checks them, and
  `make all-tests` and `make release` run it, so a release needs elan installed; `LeanModelTest` fails when a Kotlin
  function and a model's copy of it differ
- `make consumer-check` also runs a Maven app that lists Micrometer 1.16, OkHttp 5, and an older protobuf-java before
  the agent, and resolves a Gradle app on Ktor 3.3 with the agent and with the Ktor plugin. The build fails on a gRPC
  module the POM doesn't name
- `make advisories` checks the libraries the agent, the proxy, the Spring Boot starter, and the Ktor plugin ship against
  GitHub's advisory database and the security advisories in each library's own GitHub repository, which the database can
  lack. It runs the `com.pambrose.advisories` 1.3.0 Gradle plugin. `make release` runs it after `make release-check`,
  and the new Advisories workflow every Monday on `master`, so an advisory published since the last release shows up
  before the next one. One of low or medium severity with no fixed version is only listed, and fails neither

### Dependencies

- Update Jackson 2.23.0 → 2.23.1, which the fat JARs and images carry and the published POM pins for embedders. It
  fixes CVE-2026-142546 and GHSA-268j-6pjg-73vh in jackson-databind, and GHSA-qfgh-52x5-cx93 in jackson-core
- Update nginx 1.31.10 → 1.31.11 in the example reverse proxy (`nginx/docker`), the nginx demo, and the container tests.
  It fixes six CVEs, among them a worker crash with TLS 1.3 (CVE-2026-141128)
- Update the demos' Python 3.15.2 → 3.15.3
- Update Spring Boot 4.0.10 → 4.0.11, the oldest the starter's tests run under
- Update Zensical 0.1.6 → 0.1.7, which builds the docs site
- Update the workflows' `github/codeql-action` 4.39.6 → 4.39.7, which fixes GHSA-r4rr-x8p7-qv2x, and
  `actions/upload-pages-artifact` 5.0.0 → 5.0.1
- Dependabot skips protobuf 4.37.x, where it skipped 4.37.0 alone: Spring Boot 4.1 and 4.2 hold an app to 4.36.2, so the
  tests run on the version such an app does
- `protoc` and the published `kotlin-reflect` have versions of their own in the catalog, 4.31.1 and 2.2.21, held back on
  purpose. Dependabot and `make versions` skip both

## [4.11.0] - 2026-12-20

### Security

- Update Netty 4.2.21.Final → 4.2.22.Final, a security release, which embedders get through the published POM. Nine of
  its 20 advisories are in modules the fat JARs and images ship: unbounded memory use and a header confusion in
  `netty-codec-http2`; request smuggling and two costly form decodes in `netty-codec-http`; OpenSSL trust restrictions
  ignored, unbounded TLS 1.3 key-update replies, and a slow PEM match in `netty-handler`; and a buffer overflow in
  `netty-buffer`. Among them are CVE-2026-147423 and CVE-2026-147407, rated high, and CVE-2026-147405
- A scrape counts against the auth identity its path was registered under, for
  `proxy.internal.maxInFlightScrapeRequestsPerIdentity` and `maxInFlightResultMBytesPerIdentity`, and the dashboard
  records it under that identity. It counted against the identity the agent's connection registered as, which an agent
  that registered paths without the gRPC `registerAgent` call left empty, so any valid token could take every in-flight
  slot and the whole result budget
- A scrape's body counts against `proxy.internal.maxInFlightResultMBytes` and `maxInFlightResultMBytesPerIdentity` as
  it's unzipped, until the proxy has answered the scrape, and a consolidated path's agents' bodies are held to
  `maxUnzippedContentSizeMBytes` together. A result counted only at its gzipped size, often a thousandth of its body,
  and only until its agent answered, so a path's agents could have the proxy hold gigabytes outside every limit; a body
  past what's left now fails as `proxy_result_bytes_limit` (503), or that agent's part as `payload_too_large` (413)
- The agent refuses an agentId from the proxy that is blank, longer than 64 characters, or holds a control or
  formatting character, failing the connect and trying again. It logs a scrape request's path, and a discovery file
  entry's path, url, and labels, escaped and cut, where it skips the entry, registers or unregisters its path, and
  scrapes it. Each was written to the agent's log as sent, so a hostile proxy, or a discovery file's writer, could forge
  lines in it
- The agent's `/debug` page shows a discovered path's URL, and a skipped discovery entry's path and url, escaped and
  cut, as its log lines show them. A discovery file's writer could forge entries on the page with a line break in one
- A relayed agent dashboard's header, its endpoints' failures and its discovery's lists, counts against
  `proxy.dashboard.agentScreensMaxMBytes` at the memory its strings take, as the rest of an agent's state does. It
  counted at its encoded size, half what a string with a character past Latin-1 takes, so an agent could have the proxy
  hold about a mebibyte past the budget for each agent's state it kept
- The proxy logs more of the lines a caller can repeat at will at most once a minute, and the repeats at DEBUG: a
  connect in the other `transportFilterDisabled` mode, a registration's cut fields and its `Connected to` line, the
  lines of a chunked result's stream, and an agent's result with a status the proxy can't serve, a content type that
  doesn't parse, or a body past `maxUnzippedContentSizeMBytes`. The connect and the body were ERRORs, as was a chunk
  past `maxZippedContentSizeMBytes`, with a stack trace. An agent, or a client scraping such a path in a loop, could
  fill the log with them
- The proxy warns of a path registration's reserved labels, labels service discovery can't serve, and cut target URL
  or source at most once a minute for each agent and path, the repeats at DEBUG, and logs `Added path` at DEBUG for a
  path the agent already serves. An agent calling `registerPath` again and again for a path logged them on every call
- The proxy's WARNs for failed TLS handshakes on the agent port, and for agent screens' refused launches and update
  streams, have a cap of twenty a minute for each kind, each handshake failure reason a kind, as its other throttled
  WARNs have. Each set shared one cap, so a flood of plaintext connections could send a refused agent's handshake
  WARN to DEBUG
- The scrape port's request log (`proxy.http.requestLoggingEnabled`, at DEBUG) names a client by its IP address. It
  looked the address's host name up in DNS, on the thread serving the request, for every connection a client opened,
  so with the proxy's log at DEBUG, clients opening a connection per request could stall the scrape port for as long
  as the resolver took
- An agent or proxy whose config URL serves a setting it refuses, such as a value of the wrong type, masks the URL up
  to its last `@` in the line it logs, as it does for a config URL that fails to load, and so does an embedded agent's
  `ConfigLoadException` and the exception's causes. Typesafe names the setting by the URL, and a password the URL class
  reads as a port and a path, one that begins with digits and holds a `/`, showed past the `/`, in a standalone
  process's last line before it exited too

### Bug Fixes

- On the screens page, a Paths row's link into a listed tool (`proxy.dashboard.links`) loads the link's own URL in the
  tool's tab. One with a fragment, as a hash-routed tool's has, gained a `/` before its `#`; one with a `/` before its
  query where the screen's `url` has none, or the reverse, now opens a new tab, where the tab loaded the other form. A
  screens page link whose path is a fragment alone, such as `#kibana/#/discover`, follows the screen's `url` with no
  `/`, as a query does
- A screens page link to an agent that hasn't connected yet, such as `/screens#proxy+orders`, opens what it names once
  the agent appears, side by side for a link that names two screens. It kept the proxy's tab alone for
  `#proxy+orders`, and opened the agent alone for `#orders+proxy`. A screen picked for Split's right pane while the
  link waits now stays, as a tab chosen then does
- Split on a screens page that holds one screen, as a proxy with `proxy.dashboard.agentScreens` on and no screens
  listed does until an agent connects, stopped the page with a script error, and, opened from a link such as
  `#orders+proxy`, kept it from adding any agent's screen until it was reloaded. It shows the one screen alone
- The screens page's All layout could stop handling its tiles with a script error when an agent's screen left the page
  just as its tile came near the view, leaving a tile coming into view blank until it was scrolled again
- Selecting a path in an agent dashboard's Paths view, on the agent's own port or relayed by the proxy, keeps the
  view's search and **Problems only**, in the list, a reload, and a copied link; the list came back whole while the
  search box still showed the search
- An agent dashboard's Paths list could keep showing a path's old state until the path next changed, if the list
  changed just as the page sent a message of its own, such as a click on the selected row; it now catches up on the
  next push
- On the dashboards, Left and Right scroll a focused region that scrolls sideways, such as a Scrape now result with
  long lines, instead of opening another view and losing the result
- A dashboard URL whose query repeats its route's own segment, as `paths/orders?path=payments` on an agent's dashboard
  or `agents/3?agentId=5` on the proxy's, shows what its path names; it showed what the query named until the first push
- A blank `PROXY_HOSTNAME`, as Compose's `${PROXY_HOSTNAME}` gives with nothing exported, counts as unset, so the agent
  connects to the proxy its config or embedded settings name, where it failed to start on
  `No proxy endpoints found in ''`. The CLI Reference now says how the proxy and agent read an empty variable: as set,
  replacing the config's value, but for `PROXY_HOSTNAME` and `DASHBOARD_USERNAME`
- A blank `DASHBOARD_USERNAME`, as Compose's `${DASHBOARD_USER:-}` gives with the variable unset, or a Kubernetes env
  entry with an empty value, counts as unset, so the dashboard's login keeps the config's username, `admin` by default.
  With a password set, the proxy and the agent refused to start, as the username was empty
- The Spring Boot starter's `prometheusAgent` health component shows an agent that has stopped for good, as a JVM
  `Error` such as an `OutOfMemoryError` stops it, as UNKNOWN with `proxy` `stopped` and the failure's class, where it
  showed `reconnecting` for as long as the app ran. `EmbeddedAgentInfo` gains `isRunning` and `failure`, which tell a
  reconnect from a stop, and the Ktor Plugin page's health route example uses them, where it showed `connecting`
- The Ktor plugin reads a boolean in its `prometheus-proxy.agent` section, such as `enabled`, `required`, or `tls`, as
  HOCON does, taking `yes`, `on`, `no`, and `off`, in any case, as well as `true` and `false`. `enabled = yes`, or
  `AGENT_ENABLED=on` through `${?AGENT_ENABLED}`, failed the app's start
- A config URL's user info, as in `--config https://user:pass@host/agent.conf`, is sent as HTTP Basic auth, to that
  host and port alone. It was never sent, so a config server that required it answered 401 and the agent or proxy
  didn't start
- Fetching a config URL is bounded: 10 seconds to connect, 30 seconds for each read, and 16 MiB, and the agent or proxy
  stops waiting for it a minute after it began and fails to start, leaving the fetch to end when the server stops
  sending or a read times out. A config server that stalled, or kept sending, held the agent's or proxy's startup
  forever, and an embedded agent's host's with it
- A config URL that redirects to another scheme, as from `http` to `https`, fails to load, naming where it redirects.
  The redirect wasn't followed, and the agent or proxy started on its built-in defaults with no error
- A config URL whose password holds a character it should have percent-encoded, a space, `/`, `?`, `#`, or `\`, fails
  with an error that masks the URL up to its last `@`, where the error showed the password, or part of it
- A config URL that fails to load logs why, such as a refused connection, an unknown host, a TLS failure, an HTTP 401,
  or a timeout, where it logged only `Cannot load config from URL`
- An agent with `agent.discovery.enabled` stays connected, and registers its discovered paths, when the proxy refuses
  every one of its static paths for a cause that can't clear, such as its `agent.metrics.proxyPath` outside the paths
  its identity's `proxy.auth` entry allows. It failed each connect instead, reconnecting every few seconds or moving on
  to the next endpoint in `agent.proxy.endpoints`, so that proxy never served its discovered paths. An agent with
  discovery off still fails over at such a connect.
- `EmbeddedAgentInfo.shutdown()`, `close()`, and `Agent.stop()` keep an interrupted caller's interrupt status, as their
  docs say. The wait for the gRPC channel to close cleared it, and the agent logged a WARN that it had failed to shut
  the channel down.
- Stopping an agent while a connect, a registration, a heartbeat, or a path's registration or unregister is in flight
  no longer logs it at WARN with a stack trace (`Cannot connect to proxy`, `Heartbeat failure`, and the like), counts a
  failure in `agent_connect_count_total` or `agent_heartbeats_total`, or shows it as the path's failure on the agent's
  dashboard: the agent's own stop ended the call, not the proxy.
- When the proxy refuses an agent's reclaim of a taken-over path because it has already dropped the agent's connection
  (`invalid_agent` in `agent_path_rejections_total`), the agent logs at INFO that its next connection takes the path
  back. It logged a WARN on every try that it wasn't retrying the path, and added a refusal to its Activity view,
  though it kept the path and its dashboard showed it retrying.
- A target that cuts its body short, by crashing, restarting, or having its connection reset partway through its
  answer, fails the scrape, as an unreachable target does: a body shorter than its `Content-Length`, or a chunked body
  with no last chunk, reaches Prometheus as a 503 and counts as a `failure` in `agent_scrape_request_count_total`. The
  agent sent the part it got, often nothing, as a successful scrape, so the target's series went stale, or lost the
  lines after the cut, while its `up` stayed 1.
- A metric filter matches a counter by both of its names, with and without `_total`, and an OpenMetrics info family by
  its `_info` name too, so a `metricNameAllow` or `metricNameDeny` rule keeps or drops it whichever format the target
  answers in. The Prometheus text format names a counter's family `http_requests_total` and OpenMetrics, which
  Prometheus asks for first, names it `http_requests`, so a rule written from what `curl` shows dropped the counter
  from Prometheus's scrapes (an allow rule) or kept it (a deny rule).
- A `PrometheusRegistry` an embedded agent serves in-process (`source(path, registry)`, the Ktor plugin, or the Spring
  Boot starter) keeps a metric or label name outside the legacy character set, such as `http.server.duration`, as it
  is when Prometheus allows UTF-8 names, as Prometheus 3 does, the way the client's own HTTP handler serves it. It was
  always written with underscores, so moving an app from a URL target to the in-process source renamed such series.
  Such series take their UTF-8 names after the upgrade (see Behavior Changes).
- A `MetricsSource` written in Java that returns null for its content type is taken to have written the Prometheus
  text format, as one that returns an empty string is, where every scrape of its path failed with a
  `NullPointerException` from Kotlin's standard library.
- With agent auth off, an agent that reconnects before the proxy has dropped the connection it lost, as after a
  half-open drop, gets its relayed dashboard on the screens page once the old connection goes, within seconds, where it
  got none for the whole new connection, its tab shown down. The wait still logs one warning and counts one `connected`
  in `proxy_agent_screens_refusals_total`; its relay's streams meanwhile end at once, normally, so the agent counts and
  logs no relay failure, and the proxy counts each of its update streams as the routine `not_registered`
- A relayed agent's Scrape now sent just as the agent's relay came up skipped the proxy's limits for relayed scrapes
  and its INFO line; it's now refused once, as the relay was down when asked. One the relay going down refused before
  it was sent no longer spends the path's 5-second cooldown
- A relayed agent dashboard's Activity view shows the agent's own feed once the feed has filled. Each new line kept one
  the agent had dropped, so a page left open, as on a screens wall, grew to 1,000 lines, past the agent's
  `agent.dashboard.activityLogSize`; the fix needs both the agent and the proxy upgraded
- A relayed agent dashboard's Activity view no longer stays empty for as long as the page is open after a change whose
  removed paths nearly filled the relay's 1 MiB message, as a discovery file emptied of about 20,000 paths can; the
  feed comes with the agent's next change
- A relayed agent dashboard whose agent has a path the proxy refuses, as one longer than `proxy.internal.maxPathLength`,
  now says it shows part of the agent's state, and that the agent may name a path the proxy refuses, and counts in
  `proxy_agent_screens_partial` as `too_large`. It left the path out and said nothing
- The scrape port finds a path Prometheus percent-encodes, such as `métriques`, which it asks for as
  `/m%C3%A9triques`, or one with `!`, `*`, or `%`, by looking the path up again with its escapes decoded once: every
  Prometheus scrape of such a path was a 404 `invalid_path`, though the dashboard and service discovery showed it
- A `proxy.service.discovery.targetPrefix` whose host has an underscore, as a Compose service's name often does, such
  as `prom_proxy:8080`, no longer fails the proxy's startup with service discovery on. A URL's path is advertised
  decoded, so Prometheus no longer encodes its escapes twice
- A proxy started from the `Proxy` constructor's `initBlock` no longer answers a scrape of an unregistered path, or a
  service discovery request, with a 500 while the block is still running
- A consolidated agent that reconnects before the proxy has seen its old connection close, as when a NAT drops it,
  takes the old connection's place on each path it registers. It joined the path beside it, so every scrape of the
  path waited on the old connection, which never answered, until the proxy evicted it, while the old connection held
  one of the path's `maxAgentsPerPath` slots and counted against its identity's `maxPathsPerIdentity` and path budgets
  a second time
- An agent that reconnects keeps an exclusive path on its new connection when a registration of the path it sent on
  the old connection reaches the proxy after the new one has registered it: the proxy refuses the late registration. It
  took the path, so every scrape of the path waited on the old connection, which never answered, and once the proxy
  evicted that one the path was gone until the agent reconnected again
- The path budgets, `proxy.internal.maxPathMBytes` and `maxPathMBytesPerIdentity`, count each exclusive path's list of
  the agents waiting to take it back, up to about 900 bytes a path, which they left out; an agent the budgets have no
  room for is left off the list, and takes the path back on its next retry once the path is free
- The path budgets could undercount a consolidated path's labels when its last agent left as another joined
- A consolidated path whose agents answer in different formats, OpenMetrics and the text format, is served in the
  format of the first successful agent with any metrics, with only the bodies in it, and the proxy warns, at most once a
  minute, naming each agent it left out and its format. It joined every body and served the mix as one format, which
  Prometheus's parser refuses, so the path's every series went stale
- The Spring Boot starter reads a blank `prometheus-proxy.agent.dashboard.username`, as `${DASHBOARD_USER:}` sets one
  with the variable unset, as unset, so the dashboard's login keeps its `admin` default, as the Ktor plugin's does.
  The agent refused the blank username and stayed off
- A Scrape now request naming a path with a second leading slash, such as `//orders`, which only a hand-made request
  sends, is refused as an unknown path, on the proxy's dashboard and a relayed agent's. On the proxy's dashboard it
  scraped `orders` outside that path's 5-second cooldown, and named `//orders` in the Activity feed and the result. On
  a relayed page the agent refused it, but the proxy's log named `//orders`
- With `allowedHosts` set, or a dashboard with no login and none set, the host of an `allowedOrigins` entry whose name
  has an underscore, such as `https://dash_proxy.example.com`, is allowed, as its Origin is. Its requests were refused
  with `403 Host not allowed` unless `allowedHosts` listed it too
- A dashboard page opened, or switched to another view, while the proxy or agent can't collect what the page shows,
  stays connected and gets the next frame collected. Its live socket closed and logged `Websocket handler failed` at
  ERROR, and again at each reconnect, for as long as collects failed
- A script that opens a dashboard's live socket with Basic Auth stays connected when it also sends a stale session
  cookie, such as one a restart lost. It was disconnected at the next `refreshIntervalSecs` tick, every time
- The Dashboard link on the proxy dashboard's agent detail names the launch the proxy checked it relays, though the
  agent registers again under another launch as the dashboard reads it
- A `-D` value is taken as written. It was read as a line of a `.properties` file, so a backslash was an escape: a
  Windows path such as `-Dagent.tls.trustCertCollectionFilePath=C:\certs\ca.pem` became `C:certsca.pem`, a password
  or token lost its backslashes, and a `\u` not followed by four hex digits stopped startup
- A config file of any name is read, as HOCON unless its extension is `.json`, `.jsn`, `.properties`, or `.props`. A
  file such as `agent.hocon`, or a Kubernetes Secret mounted with no extension, failed to load with an error naming a
  file that doesn't exist, `agent.hocon.conf`
- A boolean option, such as `--admin` or `--tf-disabled`, given in an `@file` argument or in quotes takes effect. It
  was set, then lost to its environment variable or the config file, with nothing logged
- `--log_level`, `AGENT_LOG_LEVEL`, and `agent.logLevel` set the level of the agent's scraping logger in its JAR and
  image too, whose Logback config held it at INFO: at `debug` its per-scrape lines never showed, and at `error` or
  `off` its warnings still did. Remove the same line, a `<logger>` for `io.prometheus.agent.AgentHttpService`, from a
  copy of `logback/docker-logback.xml`
- A certificate or key given as PEM text, or its base64, in `CERT_CHAIN_PEM`, `PRIVATE_KEY_PEM`,
  `TRUST_CERT_COLLECTION_PEM`, or a `tls.*Pem` setting, is read past any text before its first `-----BEGIN` line, such
  as the `Bag Attributes` lines `openssl pkcs12` writes. Such a value, which worked as a file, was refused
- An embedded agent started on a thread whose context class loader can't see the agent's jar, such as a `ForkJoinPool`
  thread in a Spring Boot fat JAR, or that has none, gets the agent's defaults. It failed to start, naming a setting
  the app never set, or saying the thread's context class loader wasn't set
- `agent_scrape_request_count_total` and the proxy's `proxy_scrape_requests_total` start each of their types (`success`,
  `timed_out`, `failure`, and the rest) at zero, and `agent_dashboard_scrapes_total` starts at zero too, as the other
  counters with a known set of labels do, so `increase()` and `rate()`, and the dashboards' Unsuccessful Scrapes, Total
  Errors (1h), and Error Breakdown by Type panels, see a single timeout or failure. Each type's first scrape created its
  series at 1, which they read as no change
- An agent with `agent.http.clientCache.maxAgeMins` or `maxIdleMins` set to 0 fails to start naming that setting,
  where it named `http.clientCache.maxCacheAgeMins` or `maxCacheIdleMins`, which no config or page has
- The proxy's and the agent's log lines, the agent's dashboard and Activity view, and a scrape's failure reason show an
  exception that carries no message, such as an `EOFException`, by its class alone, and the failure reason of a result
  the proxy couldn't process names the exception's class. They read `EOFException: null`,
  `Error processing scrape response: null`, or `Fatal JVM error OutOfMemoryError: null`, or ended in a dangling
  separator
- `proxy_agent_connection_duration_seconds`, an agent's uptime on the proxy's dashboard, how long the agent's own
  dashboard says it has been connected, the windows in which both dashboards' activity feeds fold like events into one
  line, and the 10 minutes the proxy keeps a gone agent's relayed dashboard are measured on the monotonic clock, and a
  relayed agent's page never shows a negative connection time. Measured on the wall clock, a clock set back, by an NTP
  step or a VM resuming, recorded connections as 0 seconds long, showed negative uptimes and connection times, and
  folded separate bursts into one line, and one set forward split bursts and dropped every unwatched agent screen at
  once
- A dashboard login no longer returns to a page whose path has a `.` or `..` segment written with `%2e`, as in
  `/dashboard/%2e%2e/other`, or before a fragment, as in `/dashboard/..#x`, and goes to the dashboard instead, as it
  does for one written with dots alone. A browser reads `%2e%2e` as `..`, and resolves the dots before the fragment, so
  a login link could send it to another page of the same site, outside the dashboard
- Agents embedded in one JVM no longer hold up each other's scrapes of HTTP targets. Each of an agent's HTTP clients
  holds a thread, and they shared the 64 of Kotlin's `Dispatchers.IO`, so past 64 clients, from many agents or from one
  whose targets use many logins, a scrape could take seconds, and with 200 agents in one JVM most failed. Each client
  now has threads of its own

### Behavior Changes

- The proxy and agent read only `BEGIN CERTIFICATE` blocks from a TLS certificate or trust collection, as Netty
  4.2.22.Final does. One in OpenSSL's `BEGIN TRUSTED CERTIFICATE` form, whose trust restrictions were ignored, is
  skipped with a WARN, and a file or PEM value that holds no other kind stops the startup. Write such a certificate
  out as a plain one with `openssl x509 -in trusted.pem -out ca.pem`
- Inside the Ktor plugin's `agent { }` block, only the builder's settings can be set without a receiver: `path`,
  `registry`, `labels`, `enabled`, or `required` there no longer compiles. It set the install block's property after
  the plugin had read it, so it did nothing, and said nothing. To read one of the install block's properties there,
  name its receiver, as `this@install.required`
- A `PrometheusRegistry` served in-process (`source(path, registry)`, the Ktor plugin, or the Spring Boot starter) to a
  Prometheus that allows UTF-8 names, as Prometheus 3 does by default, writes a metric or label name outside the
  legacy character set as it is, so after the upgrade a counter named `my.requests` is stored as `my.requests_total`,
  where earlier releases stored it as `my_requests_total`. Change the queries, recording rules, alerts, and
  dashboards that name such a series with underscores, or keep the old names by setting the scrape job's
  `metric_name_escaping_scheme` to `underscores`.
- Unzipped scrape bodies count against `proxy.internal.maxInFlightResultMBytes` and its per-identity share,
  `maxInFlightResultMBytesPerIdentity`, until the proxy has answered each scrape, where only the results as sent, most
  of them gzipped, counted. A proxy with many large scrapes in flight at once can answer 503
  (`proxy_result_bytes_limit`) where it answered 200: raise the budgets, above all where they were set explicitly, or
  the heap, a quarter of which is the default
- A consolidated path's agents' bodies are held to `proxy.internal.maxUnzippedContentSizeMBytes` (10 MiB) together,
  where each agent's was held to it alone. An agent whose body is past what the others' bodies leave answers 413
  (`payload_too_large`) and is left out of the merge, so the path's series from that agent go missing, and which agent
  that is can change from one scrape to the next. Raise the limit for a consolidated path whose agents serve more than
  it between them
- The proxy refuses a path past its path budgets, `proxy.internal.maxPathMBytes` or `maxPathMBytesPerIdentity`, with
  a new cause, `PATH_BUDGET_FULL` (`path_budget_full` in `proxy_path_rejections_total` and
  `agent_path_rejections_total`), in place of `PATH_LIMIT_REACHED`, and the agent retries it, with its usual backoff,
  registering the path once enough paths go to make room. An agent of an earlier release, which didn't retry the old
  cause either, counts the new one as `unspecified` and tries the path again only when it reconnects
- A config URL's user info now reaches its server, as HTTP Basic auth, where it was dropped before, so a server that
  refuses credentials it doesn't expect, as some do even for a file anyone may read, answers 401 and the agent or proxy
  doesn't start: take user info the server doesn't need out of the URL. Over plain `http://`, the credentials go in
  the clear, which the startup warning now says. A config URL with a `:` (`%3A`) in its user name, which Basic auth
  can't send, and which loaded before, is refused
- With service discovery on, a `proxy.service.discovery.targetPrefix` whose port is outside 1-65535, such as
  `proxy:0`, or whose URL has an encoded `/` (`%2F`) in its path, which Prometheus would send as a `/`, now fails the
  proxy's startup
- A `-D` value whose backslashes were doubled to survive the escapes, such as `C:\\certs`, now keeps both: write each
  backslash once
- A `-D` key that isn't a config path, such as `-D.agent.name` with its leading dot, or one with a character a path
  can't hold unquoted, such as `$` or `{`, now stops startup naming the key. It was ignored
- The proxy refuses to start with a `proxy.auth` path pattern that is blank, `""` or `"/"`, or has whitespace, a
  control or invisible formatting character, or `#`, naming the identity and the pattern. No path the proxy accepts
  can match one, so the identity's agents were refused every path its other patterns didn't match, with nothing said
  at startup
- `BaseOptions.dynamicParams`, the `-D` options, is a read-only `Map`, so Kotlin code that changed it, which changed
  only the dashboard's "Overrides (-D)" row, no longer compiles. Its getter still returns a `java.util.Map`, so code
  compiled against an earlier release runs unchanged

### Documentation

- `proxy_service.proto` says the proxy answers a call naming another identity's agent as `INVALID_AGENT`, as it has
  since 4.10.0, and sends `BINDING_MISMATCH` only for an agentId that isn't the connection's. It said an identity
  mismatch was a `BINDING_MISMATCH`, so an agent written from it would read the answer as its connection going away
- `llms.txt` and the coding-agent skill give what 4.10.0 added: a dashboard without a login answering only to the
  machine's own names unless `allowedHosts` lists others, `agent.tls.enabled` for a proxy whose certificate a public CA
  issued, the admin and metrics ports' `host`, and the Helm charts' `networkPolicy`
- The docs site's new Alternatives page compares Prometheus Proxy with PushProx, tunnels (Cloudflare Tunnel, Tailscale,
  ngrok, frp, Chisel, inlets), Prometheus in agent mode and vmagent, the Pushgateway, and scraping through a Kubernetes
  API server, and says when each fits well
- The docs site's new Scaling & Sizing page gives what one proxy was measured carrying on Linux, up to 1,000 agents and
  99,000 paths, and how to size its heap and CPU, an agent's `maxConcurrentClients`, and the scrape of the proxy's own
  metrics
- Add the December 16, 2026 test suite review (`docs/TESTS_REVIEW_DECEMBER_16_2026.md`): 72 findings (10 high, 48
  medium, 14 low) on tests that wouldn't catch the regression they're named for and behavior no test asserts, backed by
  a Kover run, with an 11-step fix plan in waves. It turned up three product issues: an empty `PROXY_HOSTNAME` that
  fails startup beside a configured proxy, the starter refusing a blank dashboard username, and a login's `next` with
  `%2e%2e` segments
- Add the December 16, 2026 code review, for correctness and idiomatic Kotlin
  (`docs/archive/CODE_REVIEW_DECEMBER_16_2026.md`, archived once each of its findings was resolved): 78 findings (13
  medium, 65 low, none high), each with a status, and an 18-step fix plan in waves. The December 4 security audit moves
  to `docs/archive/`, since each of its findings is resolved, won't be fixed, or waits on the agent's HTTP client
- The network demo's `filter` step says the old connection's row stays for about 10 seconds, as it does, not 20, and
  no longer says Recent scrapes shows the inventory's gzipped size

### Build & Tooling

- A load harness, `make load-tests` (`LOAD_PROFILE` smoke, small, medium, or large) and the manual Load Tests
  workflow, runs the proxy's fat JAR and farms of embedded agents as processes of their own, every limit at its
  default, and fails on any SLO a scenario breaks: latency and the proxy's heap as the fleet grows to 1,000 agents and
  99,000 paths, a ceiling well above the Prometheus rate, an overload shed with 503s and recovered from, agents
  restarting under load, large payloads, an agent's concurrency, and nothing left behind. Each run writes a report with
  its scaling curves to `build/reports/load/`. A `LOAD_` variable on make's command line that the harness doesn't
  read, such as `LOAD_SETTINGS`, fails the run, naming the ones it reads. It adds HdrHistogram 2.2.2 as a test
  dependency
- `make github-release` creates the GitHub release as a draft, uploads its files one at a time, and publishes it once
  the draft has them all, so a dropped connection, which stopped the 4.10.0 release's uploads twice, leaves a draft
  that running it again finishes, where `gh release create` deleted the release. An upload counts once the draft has
  the file, even when `gh` reports a lost reply as a failure
- A release signs as it did before 4.10.0, and as the maintainer's other projects do: the publish targets export the
  signing key, which has gpg ask for its passphrase in the terminal, and give it to Gradle in memory with its
  passphrase from the keychain, in place of 4.10.0's signing with gpg through `bin/release-gpg.sh`
- `make release-check` and the publish targets fail unless `GPG_SIGNING_KEY_ID` names the release key, the one whose
  fingerprint the security guide gives, and no other
- Fix a flaky `DashboardServerSecondPageTest` case, "a targeted change whose predicate throws should cost only that
  change": it sent one predicate twice, which the server counts once when both land in one batch
- Fix a flaky `LoadDriverTest` case, "an open loop should send every scrape due in its step, and count each good body":
  its 50 ms bound on how late the driver sends isn't checked on GitHub, whose shared runners can stall that long
- Fix a flaky `DashboardPushTest` case, "a page that stops reading should be closed once its buffer is full": its
  stalled page now names its view in its route, so its large frame is the session's first, which the outbox always
  takes, where a tick's frame still waiting could have the outbox refuse it and end the session
- CI keeps no secrets. The Claude Code workflow (`claude.yml`), which answered @claude in issues and pull requests, is
  removed along with its token. Coverage goes to Codecov from a job of its own, authenticated with the run's OIDC
  token in place of a stored token, so the job that runs the build has neither a secret nor an OIDC token
- Pushes to `develop` save the Gradle cache, as pushes to `master` did alone: pull requests restored one as old as the
  last release and downloaded what had changed since from Maven Central, whose rate limit (429) failed jobs. A pull
  request's run still only reads it
- The build no longer uses the `com.pambrose` convention plugins (`envvar`, `kotlinter`, and `testing`). It applies
  kotlinter itself, as the Ktor plugin and the Ktor and plain Kotlin demos do, and `build.gradle.kts` sets the test
  tasks' JUnit Platform and logging and reads a developer's `.env` into the `Test` and `JavaExec` tasks, as they did
- The tests run without the environment variables an agent or a proxy reads, such as `PROXY_HOSTNAME`, whether a
  developer's `.env` or shell sets them: one set there failed the specs that check what a config gives, or had them
  skipped
- `make js-tests`, which CI's `build` job runs after `make js-check`, runs the dashboards' scripts in jsdom with Node's
  test runner (`src/test/js`), so a change to what `screens.js` or `dashboard.js` does fails a test, where only a change
  to their text did; Dependabot keeps its exact-pinned jsdom current

### Dependencies

- Update the images' `gcr.io/distroless/base-nossl-debian13` base to its latest digest, `f21fdfe` → `aab9cf5`, whose
  `libc6` (`2.41-12+deb13u6`) fixes CVE-2026-136270, a HIGH finding the image scan fails on
- Update netty-tcnative-boringssl-static 2.0.86.Final → 2.0.87.Final, natives included, for its TLS hardening: ALPN
  protocol names capped at 255 bytes, non-certificate PEM blocks skipped in a certificate chain, and peer-supplied
  strings decoded with a fixed charset
- Update Ktor 3.6.2 → 3.6.3, a bug-fix release, which embedders get through the published POM
- Update common-utils 6.0.0 → 6.1.0, which embedders get through the published POM; its JVM modules' code is unchanged,
  and the libraries it brings are at the versions this build already sets
- Update Logback 1.6.8 → 1.6.10, which only the fat JARs and images carry; its changes are to its Kryo encoder and
  decoder, which neither uses
- Update Spring Boot 4.2.0 → 4.2.1, which the starter compiles and tests against and the Spring Boot demo runs on
- Update the Ktor demo's Micrometer 1.18.0 → 1.18.1, the version Spring Boot 4.2.1 manages
- Update Kotest 6.2.7 → 6.3.0; tests only
- Update Gradle 9.9.3 → 9.9.4
- Update detekt 2.0.0-alpha.7 → 2.0.0-alpha.8
- Update kotlinter 5.7.0 → 6.0.0, whose newer ktlint wants braces on every entry of a `when` with a braced or
  multiline entry (`when-entry-bracing`)
- Update the docs site's Zensical 0.1.5 → 0.1.6, with zensical-ui 0.0.44 → 0.0.45, in `website/uv.lock`

## [4.10.0] - 2026-12-09

### New Features

- The Helm charts' `networkPolicy` value adds a NetworkPolicy that admits each of the pod's ports only from the peers
  listed for it: the proxy's HTTP port from `prometheus`, its gRPC port from `agents`, and either chart's metrics and
  admin ports from `scrapers`
- `admin.host` and `metrics.host` (`--admin_host`, `ADMIN_HOST`, `--metrics_host`, `METRICS_HOST`), for the proxy and
  the agent, set the address the admin and metrics ports listen on: every interface by default, as before, or
  `127.0.0.1` to keep them on the host. The dashboards' Settings show each port's address
- `agent.tls.enabled` (`--tls`, `TLS_ENABLED`) connects the agent over TLS with no certificate set, trusting the
  proxy's certificate by the JVM's trust store, as for a proxy behind a load balancer with a public CA's certificate;
  an embedded agent sets it with the builder's `tls()`, or the Spring Boot starter's and the Ktor plugin's `tls`

### Security

- An admin port's `/healthcheck` no longer sends a failing check's exception to its client; the proxy or agent logs it
  instead (common-utils 6.0.0)

- Any client of the agent port could open a dashboard relay update stream, even with
  `proxy.dashboard.agentScreens` off, and keep it open with keepalives carrying content, each of which the proxy
  parsed at up to 83 times its size, so a few such streams could fill the proxy's heap. The proxy now refuses a relay
  stream it granted no relay before reading from it, and, with the transport filter off, one whose first message names
  no agent, and refuses, unparsed, a relay update larger than the 1 MiB an agent sends
- The agent port sets gRPC's 4 MiB message limit itself, and with the transport filter on, where each connection is
  one agent, limits a connection to 64 open calls and 200 stream resets in 30 seconds, which gRPC leaves unlimited
- The proxy warns at startup when `transportFilterDisabled` is on with fewer than two `proxy.auth` identities, since
  agents that share an identity can then read one another's scrape requests
- The agent fails a scrape whose query parameters from the proxy hold a character outside printable ASCII, without
  asking the target: a CR and LF there would have ended the request line and sent the target a second request
- A proxy that doesn't read the agent's results or relayed Scrape now replies no longer makes the agent hold them
  without limit: the agent queues a few, then stops scraping until the proxy reads them, and answers at most 16
  Scrape nows that wait to be read
- A metric filter drops a metric name longer than 1,024 characters without matching it, and checks the scrape's
  timeout at each line, since a target's long names could keep its regexes running far past it
- Every dashboard response carries a `Content-Security-Policy` that runs scripts only from the dashboard's own files
  and its pages' two inline scripts, by their hashes, and refuses plugins, `<base>`, and forms posting elsewhere, so
  markup slipped into a page, such as a relayed agent's text, can't run a script; and `X-Content-Type-Options: nosniff`
  and `Referrer-Policy: same-origin`, so the Links column doesn't tell another site the page's address
- A dashboard page's message that changes only its message count no longer re-renders the page, so a client sending
  them in a loop can't have the proxy render it every 100 milliseconds; the Paths view draws at most 500 rows, as an
  agent's list does, and a page is sent its table only when it changed
- The limit on wrong dashboard logins from every address together no longer refuses an address that logged in rightly
  within the last week, so a guesser with many addresses can't lock everyone out, and the addresses of one IPv6 /64
  share a per-address limit
- The dashboards log each sign-in and Log out at INFO, with the client's address
- The proxy's scrape port and the dashboards no longer send a `Server` header naming Ktor and its version, or
  `X-Engine: Ktor`
- An agent sending relayed dashboard changes in a loop no longer has the proxy rebuild its whole page at each one and
  push it to every viewer: the proxy shows only changes that change something, pushes each agent's pages at most four
  times a second, and reads at most 50 of an agent's relay messages a second after the first 200, slowing a faster
  agent. A dashboard page that stops reading is closed once 4 MiB of updates wait for it, as well as 32 updates
- On the screens page, a restarted agent's new launch takes over its old tab only if it has the same identity, and a
  relayed agent's tooltip and frame title name its identity. With agent auth off, a second connection naming a launch
  whose agent is still connected gets no relay
- The proxy logs each relayed Scrape now at INFO, with the viewer's address, and warns, at most once a minute for each
  kind and identity, when it refuses an agent's relay launch or update; a relay update stream naming a second agent
  counts in `proxy_binding_mismatches_total`. An agent's Scrape now refusal shows as a 502, so an agent answering 401
  no longer reloads the viewer's page
- The proxy bounds the memory its paths hold, as it estimates it, since the path limits count paths and a path's
  labels and metric series can take tens of KiB: past `proxy.internal.maxPathMBytes`, half the JVM's max heap by
  default, or `maxPathMBytesPerIdentity`, half that for one identity when two or more can connect, it refuses a
  registration as `PATH_LIMIT_REACHED`, and stops recording paths' new metric series, warning once a minute. New gauges
  `proxy_identity_path_bytes`, `proxy_path_max_bytes`, and `proxy_identity_path_max_bytes`, Grafana panels, and the
  `ProxyIdentityNearPathBudget` and `ProxyNearPathBudget` alerts follow them
- Service discovery builds its response again only once the paths change, rather than for every request, each of which
  took about 9 KB a path
- One identity's agents can no longer take every scrape in flight, or fill the heap with results: they may hold
  `proxy.internal.maxInFlightScrapeRequestsPerIdentity` of the in-flight slots, half by default with two identities or
  more, past which a scrape gets a 503 `proxy_identity_in_flight_limit`, and the results in flight, chunked transfers
  included, may hold `maxInFlightResultMBytes`, a quarter of the JVM's max heap by default, and one identity's
  `maxInFlightResultMBytesPerIdentity`, half that, past which a scrape fails with a 503 `proxy_result_bytes_limit`.
  `proxy.internal.maxAgentsPerPath` (100) bounds the agents on a consolidated path, each of which a scrape of it goes
  to; another is refused as `PATH_FULL`, which the agent retries
- Each GitHub release has its Docker images' digests (`IMAGE_DIGESTS`) and a `SHA256SUMS` of them and its JARs,
  signed with the release key, and each image an SBOM and the full provenance of its build; the security guide's
  Verifying a Release section shows how to check them
- The Quick Start's Docker commands publish the proxy's scrape port on the host's `127.0.0.1`, and its JAR downloads
  show the check of the release's signed `SHA256SUMS`
- The repository ignores every `.env`, such as the one `examples/cloud-proxy` asks for, with its TLS key and tokens
- The nginx example's image is pinned by digest, its `run.sh` publishes its plaintext port on `127.0.0.1` unless
  `PUBLISH_ADDRESS` names another address, and its `nginx.conf` passes to `proxy-host` rather than a LAN host
- A discovery file can no longer include another file, a URL, or a classpath resource, or read an environment
  variable through a `${...}` substitution, so whoever writes it can't pull in the agent's config or its token; its
  substitutions resolve against its own values
- The proxy and agent warn at startup when they read their config over plain `http://`, where anyone on the network
  path can change any setting
- A WARN or ERROR any client can cause on each call, for an unknown scrape path or an agent-port call naming another
  agent, an unknown one, or a path it may not register, is logged at most once a minute for each path or caller, and
  the rest at DEBUG; each kind of these, the bad-token WARN, the relay's, the agent's for a path it doesn't serve, and
  the dashboards' login, Origin, and Host lines let through at most twenty a minute in all, so rotating addresses
  earns no fresh lines, and the first line past that says the rest go to DEBUG
- A request the scrape port or a dashboard can't read, such as one with a malformed percent-escape, gets a 400, logged
  at DEBUG, in place of a 500 and a stack trace at WARN; an uncaught exception's message is logged escaped and cut,
  and a JVM Error, such as an `OutOfMemoryError`, is rethrown rather than answered as a 500
- The agent logs what the proxy, a target, or a client sent, a rejection's reason, a status's description, a scrape
  failure's message, or a path, with its control characters escaped and its URLs' credentials redacted, cut to 512
  characters, so it can't forge log lines or hide a forwarded token on a terminal
- New counters show attacks the logs alone did: `proxy_tls_handshake_failures_total`, by reason, for the agent port's
  failed TLS handshakes, whose plaintext and refused clients the proxy also warns of, once a minute for each address;
  `proxy_dashboard_refusals_total` and `agent_dashboard_refusals_total`, for dashboard requests refused for their
  `Origin` or `Host`; and `proxy_agent_screens_refusals_total`, for the relay's refused launches and update streams,
  and the proxy now also warns of an update stream it granted no relay. Grafana panels chart them, and
  `grafana/alerts.yml` adds alerts on them, on binding mismatches, on refused agent connects, and on wrong and blocked
  dashboard logins

### Behavior Changes

- Deprecate `agent.http.clientTimeoutSecs` (`--client_timeout_secs`, `CLIENT_TIMEOUT_SECS`) and
  `agent.internal.cioTimeoutSecs`, which have no effect: each scrape's timeout is `agent.scrapeTimeoutSecs`, or
  Prometheus's scrape timeout when that's shorter. The agent still takes them, any value, and warns when one is set.
  The agent dashboard's settings no longer show a client timeout
- `--log_level` (`logLevel`, `PROXY_LOG_LEVEL`, `AGENT_LOG_LEVEL`) sets the proxy's or the agent's own loggers,
  `io.prometheus`; a standalone process's `info` or quieter still sets its libraries' too, but `debug` and `trace` no
  longer do, since grpc-netty logs each agent's token at DEBUG and Ktor's client a target's credentials at TRACE. Set a
  library's level in a Logback config
- A proxy or agent whose admin or metrics port listens on every interface, the default, logs a WARN for it at
  startup, and so does a proxy whose agent port takes plaintext from other hosts, and an agent connecting to a
  non-loopback proxy in plaintext (common-utils 6.0.0)
- A dashboard with no login and no `allowedHosts` answers only to `localhost`, the machine's host name, the name it
  listens on, and IP addresses, so a page whose DNS name rebinds to its address gets a 403; list the names viewers use
  in `allowedHosts`. One with a login still answers to any name, and the startup log names the hosts either way
- A path of `.` or `..`, its dots percent-encoded or not, with or without `;` parameters, one with a `\` or an encoded
  `/` or `\`, and one with an invisible formatting character, such as U+202E, is refused like a multi-segment path: by
  the agent at startup and by the proxy at registration, and a discovered one is skipped. The Spring Boot starter's
  default path leaves such characters out. A logged value shows a formatting character escaped
- The proxy tells an agent less about other identities: a refused takeover says another identity serves the path, not
  which, `unregisterPath` answers the same whether or not another agent serves the path, `registerPath` and
  `pathMapSize` return the agent's own path count, not the proxy's, and a refusal for the proxy's full path budget
  leaves out its figures. With `transportFilterDisabled`, a call naming another identity's agent is answered as one
  naming an unknown agent (`INVALID_AGENT`, or `NOT_FOUND` on a stream, where it was `BINDING_MISMATCH` or
  `PERMISSION_DENIED`). The proxy's log and its binding mismatch count keep the details
- The proxy refuses a multi-segment path as `Invalid path`, as the other path refusals, and logs it at WARN the first
  time an agent is told, not at ERROR each time
- A dashboard's `path` (`--dashboard_path`, `DASHBOARD_PATH`) must be letters, digits, `-`, `.`, `_`, and `~` between
  slashes, with no `.` or `..` segment: the proxy or agent refuses any other at startup while its dashboard is on, as
  the path goes unescaped into the dashboard's pages and its session cookie

### Documentation

- The docs no longer say `agent.http.enableTrustAllX509Certificates` turns off all HTTPS verification: it trusts any
  certificate chain, but the agent still checks that the certificate names the target's host. The Security page says
  the agent limits each header line of a target's response but not how many there are
- The Spring Boot Starter page shows a `SanitizingFunction` that masks the agent's secrets in Actuator's `env` and
  `configprops` endpoints, keys ending in `pem` among them, which Spring Boot's likely-sensitive keys miss
- Add the December 4, 2026 security audit against the OWASP Top 10:2025
  (`docs/archive/CODE_REVIEW_DECEMBER_4_2026.md`, archived once each of its findings was resolved or deferred): 44
  findings (9 medium, 20 low, 15 info, none high), each with a status, and an 11-step fix plan in waves. The November
  26 review moves to `docs/archive/`, since all 70 of its findings are resolved

### Build & Tooling

- The release signs with gpg itself, through `bin/release-gpg.sh`, so the Gradle build that publishes, and its
  plugins, are given only the key's fingerprint, never the key or its passphrase; the publish targets run Gradle
  without a daemon, and the Gradle wrapper pins its distribution's SHA-256. `make github-release` finishes a release a
  stopped run left as a draft, and checks one already published rather than changing it, since releases are immutable
- Dependabot proposes netty-tcnative updates, which it used to ignore
- The `@claude` workflow runs only claude-code-action's own tools (`--permission-mode acceptEdits`), refusing any
  other call that a comment it reads asks for
- `CiHygieneTest` fails a Dockerfile whose base image isn't pinned by digest
- The test JVMs keep every exception's message (`-XX:-OmitStackTraceInFastThrow`), which MockK reads to mock a
  call through an extension property; once the JIT compiled one, some `ProxyHttpConfigTest` specs failed
- Pull requests go to a new `develop` branch, and `master`, the default branch GitHub shows visitors, holds the last
  release, so the README, the files the docs site links to, and the Claude Code plugin's marketplace no longer show
  what isn't released. `make release` cuts a release from `develop` and, once the GitHub release is up, fast-forwards
  `master` to it (`make release-promote`) before deploying the docs site from it; `make release-check` fails a release
  `master` couldn't fast-forward to. The workflows run on pushes to both branches, Dependabot's updates go to
  `develop`, the docs site's edit links open `develop`'s pages, and a new `Base Branch` check, which `master`'s
  protection requires, fails a pull request into `master` that isn't from a `hotfix/` branch. `docs/RELEASE.md`'s new
  Hotfixes section has the path for a fix the last release can't wait for, and `CiHygieneTest` pins the branches

### Internal

- The skill's evals' second pass, on 4.9.0, in `docs/llm-evals.md`'s Results, and the `docker-tls` case's criteria
  accept an `AGENT_CONFIG` relative to the image's working directory, `/app`, as the docs write it, which the judges
  had failed

### Dependencies

- Update common-utils 5.5.0 → 6.0.0
- Update Dokka 2.3.0 → 2.3.1
- Depend on the Ktor server modules the proxy and agent use, not the `io.ktor:ktor-server` umbrella, which brought every
  Ktor server plugin onto the fat JARs' and embedders' classpaths

## [4.9.0] - 2026-12-03

### New Features

- A Claude Code plugin with a skill for the coding assistants of apps built with the project, in
  `plugins/prometheus-proxy`, which the repository's `.claude-plugin/marketplace.json` lists:
  `/plugin install prometheus-proxy --marketplace pambrose/prometheus-proxy` installs it. The skill, in the Agent
  Skills format other assistants read too, helps an assistant choose a standalone or an embedded agent, embed it in a
  JVM, Ktor, or Spring Boot app, configure the proxy and standalone agents, write Prometheus's scrape config, and find
  why a scrape fails, with rules for the mistakes an assistant makes, such as a setting that doesn't exist. Its code
  blocks are the docs' snippet sections: `AgentSkillTest` fails a block that isn't its section as it is, a link to the
  docs site or to the skill's own files that doesn't reach its page and section, front matter outside the format's
  limits, and a plugin version other than the release the docs give, and the website's config key, default, and metric
  name specs check the skill too. Its version is bumped with the release (`RELEASE_VERSION_FILES`), and the
  stale-version check names a manifest's `"version"`
- The docs site serves its pages as Markdown for LLMs and coding assistants: each page's `index.md` beside its HTML,
  with its code examples in place of the snippet markers its source holds, `llms.txt`, which links to each, and
  `llms-full.txt`, every page but the demos' in one file. `make build-site` writes them after the site with
  `scripts/llms_export.py`, and fails on a page missing from the navigation, a broken link to a page, or a snippet left
  unresolved. `prometheus-proxy.com/llms.txt` was a 404. A page's summary in `llms.txt` is its front matter's
  `description`, which its search and link-preview description gives too, or its first sentence; seven pages whose
  first sentence doesn't say what they cover, such as TLS Setup, which has none, now have a `description`
- The agent and the proxy warn at startup about each key of their config section, `agent` or `proxy`, that isn't a
  setting, which HOCON ignores, so a misspelled or made-up setting had no effect and nothing said so:
  `agent.scrapeTimeoutSec isn't a setting, so it has no effect; did you mean agent.scrapeTimeoutSecs?`. It covers a
  config file or URL, `-D` settings, an embedded agent's `Config` and `setting()`, and the Ktor plugin's and the Spring
  Boot starter's `settings`, and leaves a file's other sections alone. The Ktor plugin warns the same way about a key of
  its `prometheus-proxy.agent` section that it doesn't read
- Two proxy gauges for the relayed agent dashboards on the screens page: `proxy_agent_screens_bytes`, the proxy's
  estimate of the memory their states hold, and `proxy_agent_screens_max_bytes`, `proxy.dashboard.agentScreensMaxMBytes`
  in bytes, both 0 with `proxy.dashboard.agentScreens` off. The proxy's Grafana dashboard shows them together in a
  Relayed Agent Dashboard Memory panel in its Dashboard row, and the Basics Demo's overview shows what's held
- TLS certificate expiry gauges, `proxy_tls_cert_expiry_timestamp_seconds` and the agent's
  `agent_tls_cert_expiry_timestamp_seconds`: the earliest NotAfter in each TLS collection the proxy or agent was given,
  from a file or PEM, by `material` (`cert` or `trust`), with no series with TLS off. Both Grafana dashboards' Overview
  rows show the days left, the agents' with a table of each agent's, the Ktor demo's Coffee Shop dashboard shows its
  agent's, and `grafana/alerts.yml` adds `ProxyTlsCertExpiringSoon` and `AgentTlsCertExpiringSoon`, which warn 14 days
  ahead
- Proxy metrics for limit headroom, connection age, consolidated paths, and relayed agent dashboards shown in part:
  `proxy_identity_paths` and `proxy_identity_agents` by `identity` (`none` for agents with no auth identity),
  `proxy_agent_paths_max`, the busiest agent's paths, `proxy_limit` by `setting` (`maxPathsPerAgent`,
  `maxPathsPerIdentity`, and `maxAgentsPerIdentity`, 0 unless `transportFilterDisabled`; 0 is none), the
  `proxy_agent_connection_duration_seconds` histogram by the same `reason` as `proxy_agent_disconnects_total`,
  `proxy_consolidated_path_agents` by `path`, and `proxy_agent_screens_partial` by `reason`. The proxy's Grafana
  dashboard adds a Paths & Limits row, with each count as a share of its limit and the consolidated paths down to one
  agent, a Connection Age panel beside the disconnects, and an Agent Screens Held in Part panel; `grafana/alerts.yml`
  adds `ProxyIdentityNearPathLimit`, `ProxyAgentNearPathLimit`, and `ProxyIdentityNearAgentLimit`, which warn past 80%
  of a limit that isn't 0. The Basics Demo's overview shows the paths by identity, and the Network Demo's the connection
  age
- Agent metrics for unserved paths, discovery, the dashboard relay, and in-process sources: `agent_paths_waiting` by
  `reason` (`taken_over`, or `retrying` a refusal that can clear or a failed call), `agent_path_takeovers_total`,
  `agent_discovery_skipped_entries` with discovery on, `agent_dashboard_relay_up` while connected to a proxy that shows
  the agent, `agent_dashboard_relay_failures_total` for an agent shown on the proxy, and `agent_stuck_sources` for an
  agent with an in-process source. The agents' Grafana dashboard adds Waiting Paths by Reason, Takeovers, and Skipped
  Discovery Entries to its Paths & Discovery row, Stuck In-Process Sources to its Scrape Activity row, and Dashboard
  Relay to its Dashboard row; `grafana/alerts.yml` adds `AgentPathsWaiting` and `AgentDiscoverySkippedEntries`
- The proxy's and the agents' Grafana dashboards link, at the top, to every dashboard tagged `prometheus-proxy`, which
  both now are, so each links to the other, and to an app's own dashboard tagged the same. The Basics Demo's overview
  linked to them, but neither linked back, and the Ktor and plain Kotlin demos' dashboards were a dead end the same way.
  Each dashboard, the project's two and the demos', also names itself in a line at its top, as the buttons that lead
  to it do, since Grafana's kiosk mode, in which the screens page shows it, hides the dashboard's title, and the
  demos' buttons keep the time range, as the project's do

### Documentation

- `llms.txt` is rewritten for people building with the project: how to choose between a standalone and an embedded
  agent, rules for writing code and config (dependency versions, settings that exist, the Prometheus scrape config,
  paths, starting and stopping an embedded agent, secrets, dashboards), and a link to each feature's page, in place of
  the proxy's internal classes, build details, and a history of each release's changes, which the Upgrading pages
  give. `LlmsTxtTest` fails a link of it to the docs site that doesn't reach a page and the section it names
- A Reference page, Using a Coding Agent (`coding-agents.md`), gives the skill's install for Claude Code and other
  coding agents, the docs as Markdown, a block of rules to paste into an app's `AGENTS.md` or `CLAUDE.md`, and the
  checks of what a coding agent wrote. The block is a snippet section, `CodingAgent.txt:agents-md`, which the website's
  specs check. The README's section is now Building with a Coding Agent, and links to the page
- The README is a landing page: the demos, the new features, the architecture, a Quick Start, embedding the agent, a
  map of the docs site's pages, and security, in place of the configuration, Docker, feature, monitoring, security, and
  troubleshooting sections it kept beside the site's, which they had drifted from. The dashboard's accessibility and
  Logback's `scan="true"`, which only the README gave, are on the Proxy Dashboard and Running in Production pages

### Bug Fixes

- The proxy dashboard's Uptime and Version stats show only the proxies running now. They asked Prometheus for the
  dashboard's whole range, and `proxy_start_time_seconds` and `proxy_build_info` carry a `launch_id` each start of a
  proxy gives anew, so every proxy that ran in the range showed beside the current one: three after two restarts in an
  hour. Both now ask for an instant, as the agents dashboard's Agent Uptime and Versions tables do.
  `DashboardMetricNamesTest` fails a panel in the dashboards or the demos' that shows one value per series (a stat,
  gauge, bar gauge, table or pie chart) and asks for a range of a per-launch series without adding the launches up.
- A login with no page to return to goes where the dashboard port's root leads: the proxy's `/screens` while it serves
  the screens page, rather than the dashboard. Log out leaves a browser on the bare login page, as does a bookmark of
  it, so signing in again from there opened the dashboard alone, while the root, and a link into the screens page,
  led to the page that holds it. `DashboardServer.safeNext` falls back to the site's `home` unless the dashboard is
  mounted at the root, where the root is the dashboard; the agent's dashboard, which has no home, is unchanged.
- A relayed agent dashboard's Scrape now runs up to four scrapes at once for each agent. The proxy counted every relayed
  agent's against one limit of four, so one agent's slow scrapes refused Scrape now on every other agent's page. The
  proxy's own button keeps its four, apart from them.
- A relayed agent dashboard showing part of the agent's state says why: larger than the proxy keeps of one agent's, as
  before, the proxy's room for every agent's state (`proxy.dashboard.agentScreensMaxMBytes`) full, or the agent sending
  its whole state again. A re-send said the state was larger than the proxy keeps, though it fit once it ended.
- The screens page removes a gone agent's tab once the proxy drops the agent's launch, 10 minutes after the agent left
  or after the last page showing it closed, or once a connected agent of the same name has a tab, but never a tab
  that's on screen. A page left open kept every gone agent's tab, so a wall of agents that come and go piled them up,
  and a restart the page saw while the old launch was still connected left two tabs of one name. The agent list
  (`<base>/agent-screens`) also names the gone agents' launches the proxy keeps, `"connected": false`, and a tab takes
  its title from it. Each pane's screen picker is filled as it opens, where each agent that connected added an option
  to every picker, work that grew with the square of the agents
- `relay_url` in `bin/screenshots-lib.sh` takes only a connected launch's address from the agent list
- The screens page no longer fills the browser's console with errors. A listed screen takes an optional `probe`, a path
  appended to its `url` that the page checks it answers at, refused at startup as a `start` is unless it begins with
  `/` or `?`; every demo's Prometheus screen sets `/-/healthy`, since Prometheus answers the check's `HEAD` of its pages
  with a 405, the Ktor Demo's debug screen `/ping`, and the Ktor Demo's coffee shop answers a `HEAD` (Ktor's
  `AutoHeadResponse`). The page also no longer posts its shown-or-hidden message to a frame of another origin, such as
  Grafana's, which never received it, and which the browser logged as an error, telling which frames those are from each
  screen's url, since Safari logs a read of such a frame's document as an error too. All's tiles take their height from
  their width (`aspect-ratio`), not from the scale the page's script sets as it measures them, which raised a
  `ResizeObserver loop completed with undelivered notifications` error each time they scaled
- A sampled gauge lets a JVM `Error`, such as `OutOfMemoryError`, through, failing the scrape, as the agent's
  connection tasks and in-process sources do. It reported the value as NaN, so a JVM in the state an `Error` can leave
  it in went on serving metrics

### Behavior Changes

- A Kotlin app compiles against the agent, the Ktor plugin, or the Spring Boot starter only with Kotlin 2.4 or later,
  where 4.8.0 took 2.3: they're built with Kotlin 2.5, whose class metadata Kotlin 2.3 refuses on the compile
  classpath, even where the app's code names none of their classes. A Java app isn't affected

### Internal

- Main and test code use collection literals (`[…]`, `[]`) in place of `listOf(…)`, `setOf(…)`, `emptyList()`, and
  `emptySet()` wherever the result keeps its type, with a `List<…>` or `Set<…>` type on each untyped declaration
  that needs one. The calls remain on the right of `+` or `-`, as an argument to an overload taking a `List` or an
  `Array`, with explicit type arguments outside a declaration, and where nothing types a set
- Evals for the Claude Code plugin's skill: eight cases that a coding agent runs with and without the plugin, which
  `make llm-evals` runs and `make llm-evals-check` checks by compiling and linting what it wrote. They cost money, so CI
  doesn't run them. See `docs/llm-evals.md`
- A release runs the skill's evals once it's published, step 10 of `docs/RELEASE.md`, and adds the pass to
  `docs/llm-evals.md`'s Results; `make release` prints the step after the Homebrew tap's
- Dependabot skips MockK 1.14.13, whose inline mocking hangs the unit tests on Java 25
  ([mockk/mockk#1666](https://github.com/mockk/mockk/issues/1666)); a later release is proposed as usual
- CodeQL is skipped, and `make release-check` doesn't wait for it, until a CodeQL release reads Kotlin 2.5; the
  pinned one stops below 2.4.30
- The Lincheck specs suppress Lincheck 4.0's deprecation of `ModelCheckingOptions` and `StressOptions`, whose
  replacement, `Lincheck.runConcurrentTest`, doesn't check `@Operation` calls, so the test compile prints no warnings
- Test strings that spell out a `$` use Kotlin's multi-dollar interpolation (`$$"…"`) in place of `${'$'}` and `\$`

### Dependencies

- Update Kotlin 2.4.21 → 2.5.0. The published code compiles at Kotlin API version 2.2, so it still runs on the
  `kotlin-stdlib` 2.2 that Spring Boot 4.0 sets: at 2.5's own API version, the agent failed its first scrape there,
  on a stdlib class 2.2 lacks. Kotlin 2.5 runs the unused-return-value checker on every source set; the build still
  runs it on main code only, now with the Kotlin Gradle plugin's `returnValueCheckerMode` and
  `returnValueCheckerModeForTests` in place of the `-Xreturn-value-checker` flag
- Update common-utils 5.4.0 → 5.5.0, built with Kotlin 2.5.0
- Update the docs site's Python lock (`website/uv.lock`): Markdown 3.11.3 → 3.11.4
- Update detekt 2.0.0-alpha.6 → 2.0.0-alpha.7. `config/detekt/detekt.yml` moves the 33 rules alpha.7 put in its new
  `standard-library` rule set, drops the `processors` section alpha.7 removed, and turns on the ten rules alpha.7
  enables by default; strings made mostly of escaped quotes and backslashes are now raw strings

## [4.8.0] - 2026-11-30

### New Features

- `EmbeddedAgentConfig.Builder.onFailure(handler)`, a `BiConsumer<String, Exception>`: a handler `startIfConfigured()`
  tells of a start that fails, once it has logged it, with the same reason and what the start threw. Each call adds
  one, and they run in turn, before the call's own `onFailure`; one that throws is logged, and the next still runs.
  `start()` tells none of them. The Ktor plugin's `agent { }` blocks and the Spring Boot starter's customizers add them
  as they make any other setting
- `EmbeddedAgentConfig.Builder.reportFailure(cause)`: logs a failure that came while the settings were being made,
  before the agent could start, and tells the builder's `onFailure` handlers, as a failed start does, for a host that
  makes the settings from its own configuration before the app's code adds the handlers. The Ktor plugin and the
  Spring Boot starter run every `agent { }` block or customizer, whatever failed, then call it, so the handlers hear of
  a file value or property the builder rejects, and of a block or customizer that throws
- `EmbeddedAgentConfig.Builder.stopTimeout` (`stopTimeout(java.time.Duration)` from Java): how long the started agent's
  `EmbeddedAgentInfo.shutdown()` and `close()` wait for its stop. Once it's up, the call returns, with a warning, and the
  agent goes on stopping on a daemon thread; a stop that fails within it throws, as one without it does, and one that
  fails after it is logged. An interrupt doesn't end the wait. Unset, the default, the wait is the agent's own, as
  before: 30 seconds, then an `IllegalStateException`, with the `TimeoutException` as its cause; `Duration.INFINITE`
  waits for as long as the stop takes, and zero or less throws `ConfigLoadException`. It's the handle's, so
  `toConfig()` leaves it out, and `toString()` shows it
- The Ktor plugin's `stop-timeout` key, which sets the agent's `stopTimeout`, a number alone being seconds. The plugin
  sets 30 seconds before the file and the `agent { }` blocks, so its wait for the agent's stop stays as long as it was;
  `AgentLifecycle` waits for the handle's `shutdown()` a second past it, where it waited 30 seconds itself
- The Spring Boot starter's `prometheus-proxy.agent.stop-timeout` property, 30 seconds by default, a number alone being
  seconds, which sets the agent's `stopTimeout`; one of zero or less fails the settings, naming the property. Through
  4.7.0 the starter's stop waited the agent's own 30 seconds, then threw out of `stop()`: Spring's phase timeout
  doesn't cut short a `stop()` that waits
- `proxy.dashboard.framingEnabled` and `agent.dashboard.framingEnabled`, `true` by default: while on, a dashboard's
  responses carry neither `Content-Security-Policy: frame-ancestors 'none'` nor `X-Frame-Options: DENY`, so any page can
  frame it; `false` sends both on every response, as 4.7.0 did. A dashboard logs a line at startup while it's on, and
  its Settings view shows it
- `proxy.dashboard.screens`, a list of `{ name, url, start }` in a config file, and the screens page it turns on,
  `/screens` on the dashboard's port: a tab per screen after the proxy's own dashboard, each with a dot that's green
  while the screen answers, in One, Split, or All layouts, with links into it (`#<id>`, `#<id>/<path>`, `#<a>+<b>`,
  `#all`), a link opened while the page is open handed to that page, and an Open in a tab on each pane. Tabs that
  don't fit one row go into a More menu with a search, which stays in view as the list scrolls and says when it matches
  no screen, and whose button's accessible name holds the words it shows, such as "More 28, 3 down"; All scrolls,
  loading each screen as it comes into view. The dashboard's bar links to it, and the port's root leads to it, before
  any login, where it led to the dashboard; its Settings view lists the screens, a login from a link into it returns
  there, with the session cookie set at `/screens` as well as the dashboard's path, and startup refuses a list the
  page can't use, naming the screen
- `proxy.dashboard.agentScreens`, `false` by default, and `agent.dashboard.showOnProxy`, `true`: with the proxy's
  dashboard on, `/screens` gets a tab for each connected agent that allows it, showing the agent's dashboard through the
  agent's own gRPC connection, so the agent needs no port of its own, or its dashboard on. The proxy serves each at
  `<base>/agent-dashboard/<launch>/`, behind its login, with the agent's Paths, Connection, Activity, and Settings views
  and its Scrape now; a hidden tab holds no session, and the agent sends its state only while one is open. Set a
  `proxy.dashboard.password`, or bind `proxy.dashboard.host` privately, first: every agent's names, targets, and
  recent scrapes show to whoever can read the page. An active/standby pair shows an agent only on the proxy it's
  connected to. Such an agent's tab, More menu entry, and pane bar carry a signal glyph, with "through the proxy" in
  its tooltip and for screen readers, and each pane's picker lists those agents in a "Through the proxy" group, so a
  tab shown through the proxy is told from a listed one. A link names such a tab by the agent's name, as a listed
  screen's by its own (`#agent-east/connection`, `Screen.aliasOf`), unless a listed screen has that id: it opens the
  agent's connected launch, or none while two connected agents give the name, so neither can stand in for the other,
  and the page's address keeps the name, so a link copied from it outlives a restart; the agent list and each agent's
  pane carry the name's id (`alias`, `data-alias`). A restarted agent, a new launch, takes over its gone tab where it
  is, green again, its frame reloaded on the new launch's page, rather than getting a second tab beside it. The proxy
  keeps at most 4,096 characters of each string an agent sends, the most an agent sends, whatever its own limits, and
  at most 64 MiB of an agent's state, counted as the memory it takes (`RelayFootprint`), not its size on the wire, the
  activity feed included whenever it changes: a larger copy keeps the newest of its feed and shows the part that fits,
  and says so. A full state the agent sends again shares those 64 MiB with the one shown, which it replaces, in part,
  once it needs the room. `proxy.dashboard.agentScreensMaxMBytes`, 96 by default, bounds every agent's state together:
  past it, the proxy lets go of disconnected agents' states, those with no page open first, and a connected agent's
  page shows the part that fits
- `proxy.dashboard.trustedProxies` and `agent.dashboard.trustedProxies`: the reverse proxies, IP addresses or CIDR
  ranges, whose `X-Forwarded-For` gives a dashboard client's address. A request from one takes the header's rightmost
  address that isn't a listed proxy, and any other keeps its peer's, its header ignored; one helper
  (`DashboardServer.clientAddress`) gives the address to the limit on wrong logins, their WARNs, the throttle on refused
  Origin and Host notices, and Scrape now's record. Empty by default; startup refuses an entry that isn't an address or
  a range, has bits set past its prefix, or holds every address. `Forwarded` and Ktor's `XForwardedHeaders` aren't
  used. The Dashboard page's nginx example passes the header in both its locations, and so does the nginx demo's
  working dashboard entrance (`dashboard-host`), whose proxy trusts nginx at a fixed address on a fixed subnet
- On the screens page, a Paths row's link into a tool the page lists, one whose `url` starts with a listed screen's,
  opens in that tool's tab, beside the proxy's dashboard in Split, rather than in a new browser tab. Ctrl-click or
  Cmd-click, and a link into a tool the page doesn't list, still open a new tab

### Security

- The Helm charts set `automountServiceAccountToken: false` on their pods, so Kubernetes no longer mounts the
  namespace's default ServiceAccount token in the proxy's and the agent's containers, neither of which calls the
  Kubernetes API. Each chart's new `automountServiceAccountToken` value turns it back on, for an injected sidecar that
  needs the token; a `--reuse-values` upgrade from a release without the value takes `false`, and `make helm-lint` fails
  on a render that mounts the token
- A URL's user info was masked only up to its first `@`, so a target or config URL whose user name is an email address,
  or whose password holds an `@`, such as `https://admin:p@ss@host/metrics`, showed the rest of it, often the
  password, in the agent's and the proxy's logs, the dashboards, `/debug`, the scrape's trace tags, a
  `ConfigLoadException`'s message, and the Spring Boot starter's logged properties. The mask now runs to the last `@`
  before the host, where the agent's HTTP client reads the host from
- The proxy's request log (`proxy.http.requestLoggingEnabled`, at DEBUG), and the line the proxy's and the dashboards'
  servers log when a client hangs up, showed the method and path a client sent raw and whole. Ktor's CIO engine passes
  control characters other than whitespace in a request line, so a client could write terminal escapes or forged lines
  into the log; both are now escaped, and a long path cut, as the scrape route's own line already showed the path. The
  agent's warning that a target's content type isn't text, which a metric filter logs, shows it cut and escaped too
- A config file that failed to parse was logged with its raw error and stack trace, and Typesafe Config quotes the text
  it stopped at, which can be a URL with credentials, such as `url "http://user:pass@host/metrics"`. Both are now
  logged redacted, as a config URL's error already was

### Bug Fixes

- An agent whose proxy took its connect and then refused it, its registration or every static path, added about three
  lines to its dashboard's Activity view on every retry: the connect, the refused paths, and a disconnect. Such a
  refusal is now a failed connect: the view shows the attempt's lines and `connect failed` once, and again only when
  the reason changes, and the connect once the proxy takes the agent; the log warns once, without a stack trace, then
  at DEBUG with the 10-minute reminder; and the Connection view shows the agent `failing`, with the proxy's reason,
  counting a connect once the proxy has registered the agent and its paths
- A line of the agent's Activity view for a burst of more than three paths counted a path past the three it names
  again each time it came back, overstating how many paths the line concerned
- The agent's Activity view showed a discovery file that couldn't be read or parsed, but not that it could again, so
  the failure looked current: a `discovery recovered` line, with the entries read, now follows, as the log's INFO
  does, on the next connection too
- The dashboards' top bar drew the status's last line over the tabs in a window about 720 to 900 pixels wide, as a
  screens page's Split pane often is, since the status shrank without a floor. The status and the buttons after it
  (`DashboardPage.barTail`) now keep together, beside the tabs while they fit, else on a row of their own above them
- A path with a second leading slash, such as `//metrics`, lost one slash at the agent and one at the proxy, which took
  it as `metrics`, while the agent kept it as `/metrics`: a `pathConfigs` entry 404ed on every scrape, a discovery
  entry was unregistered and registered again on every reconcile, taking over a static `metrics` as it did, and
  `agent.metrics.proxyPath = "//"` left the agent collecting its metrics for a path it never registered. The agent now
  refuses such a path, as it does one of more than one segment (see Behavior Changes)
- With `agent.internal.rejectedPathRetryMaxSecs = 1`, an agent whose path another agent took over sent reclaims as fast
  as the proxy refused them, since its reclaim task slept until a second before the next try was due, and woke at the
  proxy's notice after each refusal to try a path due within a second. Otherwise it tried each reclaim a second early.
  It now sleeps until a try is due, and tries the paths due within a second of it only once one is
- An agent whose taken-over static path the proxy refused to give back for a cause that can't clear, such as an
  identity no longer allowed it, dropped the path but stayed connected even when that left it serving nothing, never
  reconnecting or failing over. Once no static path is registered, taken over, or waiting to be retried, and discovery
  is off, its reclaim task now ends the connection, as the static retry task does when a rejection turns out not to
  clear, so the agent reconnects, and a proxy that refuses every static path at connect sends it to the next endpoint
- The proxy let a second `writeChunkedResponsesToProxy` stream on a connection, or of an identity with the transport
  filter disabled, extend or finish a chunked transfer the first had opened, and the two could update its checksum,
  byte count, and buffer at once, which could corrupt the result or let it past `maxZippedContentSizeMBytes`. Only the
  stream that opened a transfer may now; the proxy warns once of another's data and ignores it
- The Helm charts failed `helm upgrade --reuse-values` from a 4.6.0 release, as the agent chart's README tells, with a
  nil pointer on `dashboard.login` (both charts) or `dashboard` (the agent chart, whose 4.6.0 had none), since that
  upgrade keeps the old chart's values. Each dashboard value the release lacks now takes its default, and `make
  helm-lint` renders both charts with such values
- A consolidated path's OpenMetrics scrape got a blank line, which OpenMetrics forbids and Prometheus refuses, for
  each agent that answered `# EOF` alone, as one whose registry is empty or whose metric filter drops every family
  does, or whitespace alone. Such a body now adds nothing to the merged scrape
- A scrape result the agent sent whole had no bound on its agent ID, URL, failure reason, or content type but gRPC's 4
  MiB message limit, and an exposition `Content-Type` kept every parameter, so an agent could make the scrape's
  response header megabytes long, or give it a parameter name with CR/LF in it, which answered the scrape 500. A whole
  result's strings are now cut to 4,096 characters, as a chunked header's are, and the content type keeps only the
  exposition formats' own parameters (`version`, `charset`, `escaping`, `proto`, `encoding`), each with a short token
  for its value
- The proxy served any status an agent reported: an interim 1xx, a 204 or 205 followed by the body, or a number that
  isn't an HTTP status. A status outside 200–599, or a 204, 205, or 304, now fails the scrape with a 502,
  `invalid_response`, as a chunked result the proxy can't use does
- `proxy.internal.maxUnzippedContentSizeMBytes` bounded only a gzipped body, so one the agent sent plain passed any
  lower limit, `0` (refuse all content) included. A plain body is now held to it too, and one past it fails its scrape
  with a 413, `payload_too_large`
- A consolidated path whose agents had all gone, but whose removal hadn't yet swept the path, took a new agent as one
  more: the gone agent stayed first, so scrapes still went to it and the dashboard showed its target, and the path
  kept its labels and `sdLabels` after the sweep, another identity's when the new agent was of another. A registration
  now takes a consolidated path's gone agents off it first, and a path left with none starts afresh, with the new
  agent's labels
- A stale connection of an agent that reconnected before the proxy saw the old one close, orphaned once the new
  connection took its last path, was only invalidated: it stayed registered, a scrape already sent to it waited for
  its eviction or `scrapeRequestTimeoutSecs`, its chunked transfer stayed buffered, and its eviction later counted in
  `proxy_eviction_count_total`. The proxy now removes it at once, failing its scrapes as `agent_disconnected`, and
  counts it in `proxy_agent_disconnects_total` with the new reason `replaced`
- Every connection to the agent port that closed, a port scanner's or a bad token's among them, scanned the whole path
  map twice under its lock, stalling scrapes on a proxy with many paths. Removing an agent now scans the map only when
  the agent serves a path, and visits only the paths whose waiting lists name it
- An agent's first authenticated call could announce its context just as its connection's removal invalidated it,
  emitting `AgentConnected` for a connection already gone, with no `AgentDisconnected` after it, and the cleanup
  service and the removal could disagree on whether an eviction counted, so `proxy_eviction_count_total` drifted from
  `proxy_agent_disconnects_total{reason="eviction"}`. A context's validity and announcement are now one state
- The proxy's stop ran its steps one after another: its gRPC, dashboard, HTTP, and stale-agent cleanup services, its
  Zipkin tracing, its metrics, then its admin and metrics servers and JVM shutdown hook. A service that failed to stop,
  took more than 30 seconds, or had already failed skipped every step after it, leaving those services and servers
  running and the proxy in the metrics every proxy in the JVM shares. Every step now runs, a service that has failed
  isn't stopped again, and the first failure is thrown with the rest suppressed. A startup that failed once an agent
  had connected, on a scrape or dashboard port that was taken, also waited out the gRPC server's 2-second grace for the
  agent's streams, and left the tracing open; it now releases with the stop's own steps, in the same order
- A `proxy.auth` path pattern written with a leading slash, such as `/team_a_*`, as agent paths are, loaded without a
  word and matched no path, so its identity's every registration was refused. A pattern now loses one leading slash,
  as a path does (see Behavior Changes)
- With service discovery on, an `sdPath` with two leading slashes, such as `//discovery`, was served at `/discovery`
  but never reserved, so an agent could register `/discovery`, whose every scrape got the service discovery document,
  and one of whitespace passed startup. Both now fail startup (see Behavior Changes)
- `unregisterPath` with a blank path threw, so its caller got `Status.UNKNOWN`; it now answers `valid = false` with a
  reason, as `registerPath` does
- A line of the proxy's Activity view for a burst named a path once per event, `/orders, /orders, /orders` for Scrape
  now clicked three times, and counted each repeat in its "and N more". It names and counts each path once, as the
  agent's view does
- A dashboard's Origin check let in any origin whose host and port matched the request's `Host`, whatever its scheme,
  ahead of `allowedOrigins`: with only `https://dash.example.com` listed, behind a reverse proxy that passes the
  browser's `Host` on, a page at `http://dash.example.com` passed it, and could read the dashboard's WebSocket with no
  login set. An `allowedOrigins` entry now pins the scheme of the host and port it names (see Behavior Changes)
- A browser's saved Basic login got past a dashboard's login page, and outlasted Log out, over plain http at any
  address but `localhost`, since the dashboard knew a browser only by `Sec-Fetch-Mode`, which browsers send only to
  https and `localhost`. It now knows one by a navigation's `Accept: text/html` or `Upgrade-Insecure-Requests`, an
  `Origin`, or a `Referer` too (see Behavior Changes)
- Each message on a dashboard page's WebSocket rendered and sent the page's whole frame at once, so a client sending
  tiny messages in a loop had the proxy or agent render its tables as fast as it sent them. A page's messages now push
  only when they change what it shows, the first at once and the rest of a burst at most once every 100 milliseconds
- A browser with a dashboard session that opened the login page, as on reloading a tab left there after signing in
  from another, went to the dashboard's base path, not to the page in the login page's `next`, such as an agent's page
- The push loop's check of each open page's session, every refresh, made it the most recently used of the 1,000
  sessions a dashboard keeps, so past that cap an idle open tab outlived a session someone had just used. Only a
  request moves a session now
- After a dashboard push failed to render once for a page, no later failure for that page was logged, however long it
  rendered fine in between. A run of failures is now logged at ERROR once and the rest of the run at DEBUG, as the push
  loop's failed collects are
- A dashboard's Scrape now showed a slow scrape's answer over a later click's result, or in the panel after it was
  closed, and said it aloud; left the panel with no close button while a scrape ran, after a plain-text refusal, or
  with no answer, so it stayed until a reload; and put any answer in as markup, a reverse proxy's HTML error page and
  its styles included. Only the latest scrape's answer now shows, the panel always has its close button, and an answer
  other than the dashboard's own result shows as text: its status, and the start of a plain-text body
- Picking a theme changed only the tab it was picked in: the dashboard's other open tabs kept theirs until reloaded.
  Every open page on the dashboard's origin now follows a change at once, said aloud only where it was made
- Ticking Problems only within a quarter second of typing in the search applied the filter twice, sending the server
  the same filter again and saying the row count twice
- A dashboard page the browser showed again from its back/forward cache, on a Back or Forward, could stay
  `reconnecting` for good: htmx's WebSocket extension took the close it made as the page was hidden, delivered only
  once the page was shown, for a deliberate one, and never reconnected. Such a page now connects again at once
- The agents' Grafana dashboard showed Not on Primary red while every agent was on its primary endpoint and green once
  one failed over, and Since Last Discovery red right after a successful read and green once discovery had been failing
  for a while, as both had the Connected stat's thresholds. Not on Primary is now green at zero and yellow from one
  agent, and Since Last Discovery green, yellow from 2 minutes, and red from 5
- `ProxyScrapeSuccessRateLow` and the proxy dashboard's Scrape Success Rate missed a proxy none of whose scrapes had
  succeeded since it started: `proxy_scrape_requests_total{type="success"}` has no series until one does, and dividing
  it gave no result, so the alert never fired and the panel showed No data. Both now take no successes as zero
  (`or vector(0)`), as do the success-rate queries on the Monitoring page and in `docs/metrics-and-grafana.md`; a proxy
  with no scrapes still doesn't fire
- A `MetricsSource` whose scrapes overlapped, two of Prometheus's or one and a Scrape now, was called again while a
  call that ignored its scrape's timeout was still stuck, once another call a scrape gave up on returned, so stuck
  calls could pile up, each holding a thread. The source is now called again only once every such call has returned
- Results queued for a response stream that failed before reading them counted neither as sent nor as `dropped` in
  `agent_scrape_result_count_total`; they now count as `dropped`. A response stream's failure also left the agent
  dashboard's `disconnected` Activity line without its reason, which it now gives
- A response stream the proxy ended without a failure, as it ends one it can't read, left the agent connected, its
  other stream and its scrapes running, until the next result for the ended stream, which was lost, so its scrape
  waited out the proxy's timeout. The connection now ends with the stream, and the agent reconnects
- An agent stopping on a JVM `Error`, such as an `OutOfMemoryError`, first waited out
  `agent.internal.reconnectPauseSecs` and logged `Waited ... to reconnect`, a reconnect it would never make. It now
  stops at once
- A TLS certificate, key, or trust collection file that exists but can't be read, such as one the process's user may
  not open, ended a standalone proxy or agent with a `FileNotFoundException`'s stack trace, and reached an embedded
  agent's host as that exception, not the `ConfigLoadException` it's documented to throw. It now fails startup as an
  invalid setting does, naming the setting and the file, as does an `SSLException` from building the TLS context
- A Scrape now, from either dashboard, of a path whose filter let the answer through unfiltered, a body not text or
  not UTF-8, logged the filter's warning, added `not filtered` to the agent's Activity view, and showed the filter
  failed open for good, so a scrape of Prometheus's that did the same later logged nothing. It now leaves no trace
  there, as it leaves none in the agent's metrics
- An agent proxy endpoint with no host, such as `:50051`, `[]`, or `http://:50051`, passed the agent's check of its
  endpoints: as the first endpoint it failed startup with a message about a Netty channel, and as a later failover
  entry it failed each connect attempt that reached it. One with text after a bracketed IPv6 address other than
  `:port`, such as `[::1]50051`, had it dropped, and the default port dialed. Both now fail startup, naming the
  endpoint (see Behavior Changes)
- A metric filter judged a sample whose quoted name comes after a blank in its braces, such as
  `{ "a.b", job="x" } 1`, by the name `""`, so an allow list dropped it and a deny list kept it. It's now judged by
  `a.b`, as it is without the blank
- `EmbeddedAgentInfo.shutdown()`, its `close()`, and `Agent.stop()` threw Guava's checked
  `java.util.concurrent.TimeoutException` for an agent that took over 30 seconds to stop, undeclared, so Java code
  couldn't catch it and a `catch (RuntimeException e)` missed it. They now throw an `IllegalStateException` with the
  `TimeoutException` as its cause, as a start that times out does (see Behavior Changes)
- The embedded builder's `path()` and `scrapeSelf()` took `/` alone as a path, and `path()` a blank URL,
  which the agent then dropped at startup with a warning, as a config file's placeholder: `start()` didn't throw, a
  `required` Ktor plugin or Spring Boot starter agent's app started without the target, and no `onFailure` handler was
  told. They now throw `ConfigLoadException`, so a Ktor plugin `paths` entry or a starter `prometheus-proxy.agent.paths`
  entry without a `url`, as an unset environment variable leaves it, fails the agent's start, as one without a `path`
  did (see Behavior Changes)
- An embedded agent refused to start for a `PROMETHEUS_PROXY` or `PROMETHEUS_PROXY_CERT` the agent can't use even when
  a `setting()` of `proxy.endpoints` or `tls.trustCertCollectionPem` called before `fromEnvironment()` replaced it, as
  the Ktor plugin's `settings` keys and the Spring Boot starter's `prometheus-proxy.agent.settings.*` properties do
  before an `agent { }` block or customizer calls `fromEnvironment()`. A variable that a `setting()` of its key, or of
  the section it's in, such as `tls`, replaces is no longer checked, whatever their order
- The Ktor plugin read the file's `path` and `labels` as it was installed, so ones it couldn't read, such as
  `labels = "team=web"` where a section belongs, failed the app's `install(PrometheusProxyAgent)` with the agent
  disabled or not `required`, and told no `onFailure` handler. They now fail the agent's start, as any other value in
  the file the plugin can't read does
- The Ktor plugin's wait for the agent's stop on `ApplicationStopping` threw `InterruptedException` out of the event
  when the thread disposing the app was interrupted, and didn't wait; a disposal that came as the engine's stop began
  could miss the stop and not wait for it; an app that stopped while its agent was starting left the agent running once
  it started, with nothing to stop it; and a second `ApplicationStarted` started a second agent. The wait now goes on
  through an interrupt, which the thread keeps, a stop under way is always waited for, an agent whose start ends after
  the app's stop began is stopped as soon as it has started, and a second start event starts nothing
- The Spring Boot starter's default path, `spring.application.name` followed by `_metrics`, kept characters the proxy
  refuses in a path, so an app named `Order Service` failed the agent's start, with an error that blamed `source()`.
  The default now makes each run of whitespace, control characters, `?`, `#`, or `/` in the name one `_`, leaving out
  those at its ends, as `Order_Service_metrics`, and the agent's default name, the app's, is trimmed
- The standalone proxy's and agent's gRPC log lines, which gRPC writes through java.util.logging, went to stderr in its
  two-line format, past Logback and its config, as a stray connection to the agent port's `Transport failed` with its
  stack trace did. The JARs' launchers now send java.util.logging to Logback (the `jul-to-slf4j` bridge, which the
  JARs carried but never installed), and the shipped `logback.xml` files set java.util.logging's levels from theirs
  (`LevelChangePropagator`), so a `<logger name="io.grpc…">` level applies. An embedded agent leaves its app's
  java.util.logging alone

### Behavior Changes

- **Every agent now keeps its activity feed from startup, though its dashboard is off.** It serves a proxy's `/screens`
  page while `agent.dashboard.showOnProxy` is on, the default, and is bounded by `agent.dashboard.activityLogSize`. The
  per-path scrape history is kept, within `agent.dashboard.pathHistorySize`, only with the dashboard on or once a proxy
  asks for the agent's dashboard. Set `showOnProxy = false` to keep neither with the dashboard off.
- **A dashboard that is off still checks its sizes, and an embedded agent shows on any proxy that asks.** With
  `agent.dashboard.showOnProxy` on, an agent with its dashboard off now refuses to start on a non-positive
  `agent.dashboard.refreshIntervalSecs`, `pathHistorySize`, or `activityLogSize`; set `showOnProxy = false` to skip the
  check. An embedded agent, built in code, with the Ktor plugin, or with the Spring Boot starter, appears on any proxy
  that turns `proxy.dashboard.agentScreens` on, unless it opts out: `setting("dashboard.showOnProxy", false)`, or the
  Ktor plugin's or the Spring Boot starter's `settings.dashboard.showOnProxy`.
- A dashboard allows framing by default, where 4.7.0 refused it on every response with no setting to allow it;
  `framingEnabled = false` restores the refusal
- With `proxy.dashboard.screens` listed, the proxy's `framingEnabled = false` sends `frame-ancestors 'self'` and
  `X-Frame-Options: SAMEORIGIN`, so its own `/screens` can still frame the dashboard and no other site can
- `startIfConfigured(onFailure)` guards its `onFailure` as it does the builder's handlers: one that throws is logged,
  and the start still returns null, where it threw out of the call
- An agent refuses a path of more than one segment, such as `app/metrics` or `//metrics`, which the proxy refuses at
  registration: a `pathConfigs` entry or `agent.metrics.proxyPath` fails the agent's startup, naming it, where the
  proxy refused the path at each connect; the embedded builder's `path()`, `scrapeSelf()`, `source()`, and
  `agentMetricsAt()` throw `ConfigLoadException` for one; and a discovery entry is skipped when the file is read, as
  one without a path or a URL is
- The agent dashboard's Scrape now drops one leading slash from the path it's asked for, as the dashboard drops it
  from the paths it shows and the proxy's Scrape now from its path, and refuses a path with a slash left, which names no
  path the agent has, where it dropped every leading slash, so `//orders` scraped `orders`
- An `allowedOrigins` entry pins the scheme of the host and port it names: with `https://dash.example.com` listed,
  `http://dash.example.com` is refused, though its `Host` matches. A host no entry names is still taken over http or
  https when it's the request's `Host`. An `Origin` other than an http or https scheme, a host, and an optional port, as
  a browser sends it, is refused
- A dashboard ignores the Basic Auth of a request with `Upgrade-Insecure-Requests`, an `Origin`, a `Referer`, or, on a
  GET not from htmx, `Accept: text/html`, as a browser's, so a script sending one of those gets the login page or a 401
- The dashboards' theme picker is one button in place of three, to take less of the top bar: it shows the theme in
  force, light, dark, or auto, and each click moves to the next, in that order; its tooltip names the theme in force
  and the next
- The dashboards' tabs are underlined, as a code host's are, in place of outlined folder tabs: each is a borderless
  link with an icon before its name, a rounded ground on hover, and the current one bold over the accent line along
  the bar's rule
- The proxy refuses to start with a `proxy.auth` path pattern that has a `/` after its leading one, such as
  `team_a/*` or `//team_a_*`, which no path the proxy accepts can match, naming the identity and the pattern
- With service discovery on, the proxy refuses to start with an `sdPath` of whitespace, `/` alone, or more than one
  leading slash, such as `//discovery`, naming it; a path of several segments, a route of its own, is still accepted
- An agent refuses to start with a proxy endpoint that has no host, such as `:50051` or `[]`, or anything but `:port`
  after a bracketed IPv6 address, such as `[::1]50051`, naming it, whether it comes from `--proxy`, `PROXY_HOSTNAME`,
  `agent.proxy.endpoints`, `agent.proxy.hostname`, or `fromEnvironment()`'s `PROMETHEUS_PROXY`: a failover entry with
  no host started and failed each connect that reached it, and `[::1]50051` dialed the default port
- An agent whose response stream the proxy ends without a failure reconnects at once, where it stayed connected
  until it had a result for that stream
- `EmbeddedAgentInfo.shutdown()`, `close()`, and `Agent.stop()` throw `IllegalStateException`, with the
  `TimeoutException` as its cause, for an agent without a `stopTimeout` that doesn't stop within 30 seconds: Kotlin code
  that caught `TimeoutException` there catches `IllegalStateException` instead
- The embedded builder's `path()` throws `ConfigLoadException` for a blank URL, and `path()` and `scrapeSelf()` for
  `/` alone as a path, where the agent skipped such a target at startup with a warning. A Ktor plugin
  `paths` entry, or a Spring Boot starter `prometheus-proxy.agent.paths` entry, without a `url` therefore leaves the
  agent off, telling the `onFailure` handlers, or fails a `required` agent's app. A standalone agent's
  `agent.pathConfigs` entry without a path or a URL is still skipped with a warning, as a placeholder

### Build & Tooling

- The dashboards' scripts are files, loaded deferred from each page's `<head>`, so htmx's back and forward don't run
  them again, and served as versioned assets, cached as `immutable` and gzipped once at startup, as htmx and the brand
  icons now are, rather than on every request; `make js-check` checks their syntax in CI
- `make check-rules`, which CI's `rules` job runs, unit-tests `grafana/alerts.yml`'s `ProxyScrapeSuccessRateLow` with
  promtool (`etc/promtool/alerts-test.yml`), a proxy none of whose scrapes succeeded included
- `make release` ends by printing the GitHub release's link and the one step left, the Homebrew tap, where it asked
  the releaser to do steps it had already done
- The build compiles without warnings: the embedded agent's thread, a deprecated Prometheus client getter in a test,
  and the Spring Boot starter's tests, which lacked the Jackson annotations on Spring's `Health`
- The demos' screenshot scripts share one `bin/screenshots-lib.sh` for finding Chrome, capturing pages, waiting, and
  writing WebP, where each had drifted from its own copy
- The demos' screenshot scripts take their shots in `build/screenshots/`, where Ubuntu's snap Chromium can write; give
  up on a capture, a `curl`, or a held page's Chrome that hangs; say why a demo command or a capture failed; and fail on
  a `CHROME` that names no program. Each demo's `make screenshots` checks for Chrome, ImageMagick, and cwebp before its
  build, the basics demo's stop an agent an interrupted tour left running, and the Kubernetes demo's no longer
  port-forward the agent's dashboard
- The demos' `demo.sh` scripts share one `bin/demo-lib.sh` for their output, the ports saved in `docker/.env`, the
  release and tool checks, `make open`, and the tour's steps, where each had its own copy. `make up-local` accepts a
  JDK when `JAVA_TOOL_OPTIONS` is set, and says so when `java` gives no version, where it exited silently; `make open`
  runs `xdg-open` on Linux, where `open` is `openvt`; `docker/.env` is read as compose reads it; `PART=08` is part 8; a
  scenario that fails ends the tour saying so; every `curl` gives up after 10 seconds; and a failed `docker info` says
  why
- The basics demo's tour started at part 9 starts agent-rogue first, and its `make logs` includes the on-demand agents;
  the Ktor demo's knobs work with a `curl` older than 7.76, and its `debug` and `secrets` with an unhealthy agent, a
  stopped proxy, or after a deploy; the Ktor and Spring Boot demos' commands say how to start a demo that isn't running;
  and the plain Kotlin demo's scale-in keeps the first ovens, its counter stops at once, and a misconfigured oven is
  removed even when its scenario is cut short
- `make screenshots`, in the repository's root, retakes every demo's website screenshots at once
  (`bin/screenshots-all.sh`): it starts each demo built from the checkout in turn and takes its shots in the
  background as soon as it's up, each logging to `build/screenshots/<demo>.log`. All seven take about 10 minutes,
  where each demo's own `make screenshots`, one after another, took about 38. `DEMOS="nginx ktor"` takes some of them
- The nginx demo starts nginx again when `keepalive` or `reset` fails or is interrupted, where it was left stopped;
  `keepalive` refuses an interval the proxy can't take, a config nginx refuses is put back with nginx's reason shown,
  and `make up` restarts nginx when it recreates the proxy
- `make release-check` requires the docs workflow's `build` job (`docs.yml/build`), which builds the site and the KDocs
  as the deploy `make release` ends with does, to have run and passed for the release commit, as its docs said; a
  commit the job never ran for passed
- The Kubernetes demo stops with kubectl's or helm's own error when a Secret, a ConfigMap, or the agent's upgrade fails,
  where it waited minutes and blamed the pod; checks a running cluster's ports before it builds; starts targets-sync
  once its script is there; and its `make up` reissues a certificate whose key is missing or doesn't match, or that ends
  within 30 days, and keeps the keys private under macOS's LibreSSL
- `make consumer-check` checks the last jar on the Maven classpath too: Maven ends the classpath file without a
  newline, so the check never looked in that jar for a Logback config, and would have failed to find the agent's own
  jar had it come last
- `unitTest` reruns when a Helm chart or the publishing-release skill changes, which the release checks' specs read,
  and no longer reruns when a demo's Python leaves bytecode (`__pycache__`) in its directory
- `bin/docker-proxy.sh` and `bin/docker-agent.sh` run the proxy and agent on one Docker network, as the Docker page
  does, where the agent connects to the proxy by its container name, or to `PROXY_HOSTNAME` when it's set, in place of
  a hard-coded `mymachine.lan`. They publish their ports on `127.0.0.1` only, no longer publish the agent's metrics
  port, which `examples/simple.conf` leaves off, and fetch `simple.conf` at the release they run, not `master`
- A container spec whose tests share one stack tears it down when one of its containers fails to start, as its
  `afterSpec` would, which Kotest skips once `beforeSpec` throws: five such specs left the containers already
  started, their Docker network, and their HTTP client running for the rest of `make container-tests`
- `DocsExamplesTest` fails on a `docker run` in the docs that publishes an admin or metrics port beyond `127.0.0.1`,
  and on a port `bin/docker-agent.sh` or `bin/docker-proxy.sh` publishes beyond it
- `DemoTourTablesTest` fails on a step of a demo's `bin/screenshots.sh` that names a tour part, `Part <n>: <name>`,
  other than as the demo's `TOUR_PARTS` does, where a part renamed in the tour left the script's copy behind
- The network demo's `heal`, `make up`, and `make tour` recreate a WAN link an interrupted heal deleted, from
  `config/toxiproxy.json`, where each failed on it, and its `proxy-down` and `proxy-up` say when the proxy is already
  stopped or running
- `.gitignore` ignores the Impeccable skill's subagents, `.claude/agents/impeccable-*` and
  `.github/agents/impeccable-*`, as it does the skill itself; an agent written for the project there is still tracked
- `DemoTourTablesTest` fails on a tour part whose section differs from the one its page's table links it to, on a
  docs-site page or section a demo links to that the site doesn't have, and on a Demos page link to a demo's part that
  lands anywhere but where the part's tour links

### Documentation

- The docs site's third critique's P2s. The Quick Start, Configuration Overview, and Kubernetes pages' Next Steps take
  the home page's rows, where they kept the theme's cards. The header's search button and icons, the theme toggle
  included, draw the site's focus ring, not the browser's own. Architecture's request-flow diagram puts Prometheus and
  the proxy outside the firewall and the agent and its app inside, as the flowcharts' zones do, and the Ktor, Spring
  Boot, and plain Kotlin demos' diagrams name each zone's side of the firewall. On a touch screen, a line under each
  diagram says a tap enlarges it. The Embedded Agent page is split in three: the Embedded Agent API page holds its API
  Reference, and Debugging an Embedded Agent its Logging and Debugging sections, with pointers where they were. Version
  history and internals on the Embedded Agent and Security pages fold into callouts that open. Running in Production's
  checklist comes first, grouped by the page's sections. Advanced Topics is consolidated mode's one home, which the
  Architecture, Agent Configuration, and Glossary pages name and link to. The network, nginx, and Kubernetes demos' long
  tour part titles are shorter, on their pages, in their READMEs, and in `demo.sh`, and their pages keep the sections'
  old anchors. Prose and link text spell nginx as nginx does
- The home page's diagram labels the agent's gRPC stream "outbound only", as the demos' diagrams do, so its arrow no
  longer reads as the agent pushing metrics. Its Benefits and Use Cases are one section, Why Prometheus Proxy, of six
  items that don't repeat each other, which names the Ktor plugin and the Spring Boot starter. It drops "High
  performance", which nothing on the site measures, and "Zero changes to existing Prometheus configuration", which
  the Quick Start's Configure Prometheus step contradicts. The README's Benefits and Common Scenarios are the same
  six items. Its Next Steps add a Fix a failing scrape row, to Troubleshooting, and its Try a demo row says the demos
  need Docker and git, and its first row is Run the Quick Start, the page it opens, where it was Install it. Its title
  says what the product does, Scrape Behind the Firewall, where it repeated the header's Prometheus Proxy just above
  it, and a lede, where bold reading text was, names the product; the edit and view-source buttons, which pushed the
  title onto a second line on a phone, are gone from it, and a browser tab and a link's preview name it Prometheus
  Proxy, where a tab said Home. Its two components are described in plain sentences, and the agent's says what a
  path is. Its diagram marks the proxy, the agent, and the firewall's edge in the accent, with the ports on its edges,
  and its boxes are narrower, so its labels read at about 13px on a phone, where they were about 9px
- The Dashboard page shows its Agents, Paths, Activity, and Settings layouts, with the Basics Demo's screenshots, where
  its only screenshots were the login page and the screens page. The demo's `bin/screenshots.sh` takes the Settings
  view's with the rest
- The demo pages' screenshots of a dashboard, Grafana, Prometheus, Zipkin, or the coffee shop show the screens page,
  open on that screen and view, as the tours have the reader work, where most showed the page alone at its own
  address. The nginx demo's shots of the dashboard behind nginx show it beside the one reached directly. The Dashboard
  page keeps its layouts of the dashboard alone, for a proxy without screens
- A screenshot's caption sits close under it, 8px, where an empty line the figure's Markdown left put it 43px under
  the screenshot and 30px over the text after it. A diagram's edge labels sit on the ground around them, a zone's gray
  or the page, where each showed a patch of the page's color on a zone, and a gray box behind a label of two lines in
  the dark theme. A diagram's focus ring traces the diagram, where it traced the whole column. A zone's title that an
  edge would cross sits in the gap beside the edge (`class <zone> title-start`), where trailing em spaces pushed it
  aside by a width that held for one drawing only: the home page's, the Basics Demo's, and the Spring Boot Demo's.
  Enlarging a diagram shows it whole, fitting the window, as the home page's did, where a taller one, each demo's, was
  drawn at twice its size and scrolled
- The Quick Start, after two design critiques (26/40, then 29/40). A copyable block only starts the proxy or agent and
  checks that it's running, where the Homebrew, `nohup`, and Docker blocks went on to stop it, so pasting one left
  nothing running; restarting, stopping, and removing are in a table with no Copy button, and running in the background
  folds into a Keep it running callout in each tab. A flow line under the title shows the ports of each hop across the
  firewall, and a You need list says what to have first. The steps are numbered, keeping their anchors. The agent's
  config has a tab for each install method, so Docker's fetches `host.docker.internal`, with the `--add-host` Linux
  needs, and Helm's a Service, with the agent pointed at the proxy's in-cluster Service, where all four shared a
  `localhost` target that a container or pod can't reach. Step 2 ends on the proxy's log and step 3 on the agent's, and
  the agent runs in a second terminal. Configure Prometheus gives Kubernetes' target and says to reload Prometheus.
  Verify has a Helm tab, with `kubectl port-forward`, puts You're done right after the 200 OK, then which hop failed for
  anything else, an agent that can't connect included. Multiple Endpoints' Prometheus side moves to Agent Configuration
  and forwarding a target's credentials is left to Security, which Next Steps lead to, with production, Troubleshooting,
  and the embedded agent. Long Helm commands break onto continuation lines, and comments sit on lines of their own, so
  nothing runs past a block's edge on a desktop. Java 17 is the JAR tab's requirement rather than the page's
- Site-wide: a set of tabs takes the focus ring around its labels while one has the focus; a tab's anchor is its
  section's and its label's, as `#installation-docker`, where it was `#__tabbed_1_3`; an option in running text keeps
  its dashes with its name; a block of output wraps rather than scrolling sideways; the text of a callout inside a tab
  keeps the reading measure, where it ran to about 94 characters a line; a success callout takes the dashboard's ok
  green; a diagram's boxes are neutral, the page's ground in a gray line, where the theme filled each with the accent's
  tint and outlined it in the accent; and a Next Steps list's lines are the dashboard's line
- `docs/DESIGN.md` says only Safari draws the dashboards' monospace stack as SF Mono: Chrome and Firefox on a Mac draw
  Menlo, so the title's 640 weight draws as bold there
- Add the November 26, 2026 code review (`docs/archive/CODE_REVIEW_NOVEMBER_26_2026.md`, archived once all 70 of its
  findings were resolved): 70 findings (4 high, 35 medium, 31 low), each with a status, and a 15-step fix plan in
  waves of steps that can run in parallel. The November 23 review moves to `docs/archive/`, since all 72 of its
  findings are resolved, and `docs/security-agent-authentication.md` links it there
- The Embedded Agent page's builder table and `EmbeddedAgentInfo` section give `onFailure`, `reportFailure`, and
  `stopTimeout`, its failure example adds the handler to the builder, and its shutdown examples set a stop timeout
  inside the hook's wait.
  The Ktor Plugin page has a new A Failed Start, and the Stop section, with an example the examples spec runs, and the
  Spring Boot Starter page the `stop-timeout` property and a customizer's `onFailure`. The Production page's Shutdown
  section and checklist, and the Cloud Platforms page, set the stop timeout inside a platform's shutdown window, such as
  Cloud Run's 10 seconds, and point to `onFailure` for reporting a failed start. The example the Embedded Agent and
  Cloud Platforms pages open with, and the Spring Boot Starter page's YAML, set a stop timeout, and its customizer
  example adds an `onFailure` handler. The Embedded Agent page's Every Setting, Every Way table gives `stopTimeout`'s
  names, and the Upgrading an Embedded Agent page has an Upgrading from 4.7.0 section, with each 4.8.0 change an
  embedding app sees and what to do about it

- The web dashboard page has a Screens Page section, and its Exposure, Login, and Behind a Reverse Proxy sections
  cover `/screens`; the proxy configuration and production pages give the setting, Troubleshooting the screens the
  proxy refuses at startup, and the README's New Features and Operational Dashboard the page and `framingEnabled`
- The basics demo lists Prometheus and Grafana as its screens, and shows each agent's dashboard through the proxy
  (`agentScreens`), its agents' listed screens left commented out in `config/proxy.conf`; its tour, README, and page
  link into `/screens`, which `make open` opens, part 9 reading agent-east's own dashboard while the proxy is down; its
  Grafana allows embedding, and `make up` builds the proxy and agent from the checkout until 4.8.0 is on Docker Hub
- The network demo's standby proxy lists its screens, each agent's own dashboard among them, since part 4 stops the
  primary, and both proxies show the agents connected to them through the proxy, so an agent that fails over gets a
  second tab on the standby's page; its tour, scenarios, README, and page link into the standby's `/screens`, which
  `make open` opens; its Grafana allows embedding, and `make up` builds from the checkout until 4.8.0 is on Docker Hub
- The Ktor demo's proxy lists its screens, the coffee shop's status page and the agent's `/debug` among them, and shows
  each version's agent dashboard through the proxy, which its links name `#coffee-shop-1-0` and `#coffee-shop-1-1`; its
  tour, scenarios, README, and page link into `/screens`, which `make open` opens, but for part 6, which stops the
  proxy and gives each screen's own address; its Grafana allows embedding, and `make up` builds from the checkout until
  4.8.0 is on Docker Hub
- The nginx demo's proxy lists its screens, the proxy's own dashboard through nginx among them, and shows
  agent-current's dashboard through the proxy, over the agent's connection through nginx; its tour, scenarios, README,
  and page link into `/screens`, which `make open` opens, and count agent-current's six streams; `make up` builds from
  the checkout until 4.8.0 is on Docker Hub
- The plain Kotlin demo's proxy lists Grafana and Prometheus as its screens, and shows each oven's agent's dashboard
  through the proxy, though an oven serves no HTTP; its tour, scenarios, README, and page link into `/screens`, which
  `make open` opens; its Grafana allows embedding, a new `make screenshots` takes the
  page's shot for the website, and `make up` builds from the checkout until 4.8.0 is on Docker Hub
- The Spring Boot demo's proxy lists the roastery's status page and Prometheus as its screens, and shows the agent's
  dashboard through the proxy, which its links name `#roastery-1-0`; its tour, scenarios, README, and page link into
  `/screens`, which `make open` opens, but while part 4 has the proxy stopped, when they give the agent dashboard's own
  address; a new `make screenshots` takes the page's shot for
  the website, and `make up` builds from the checkout until 4.8.0 is on Docker Hub. Its README's Quick Start no longer
  says twice what `make up` runs, the second time without that
- The Kubernetes demo's proxy lists Prometheus's targets as its screen, whose address `demo.sh` gives it through the
  proxy chart's `env`, and shows the agent's dashboard through the proxy, named for its pod, so it needs no
  port-forward, which `./demo.sh agent-dashboard` still gives the agent's own port; its tour, scenarios, README, and
  page link into `/screens`, which `make open` opens; `make screenshots` adds a shot of the
  page, and `make up` builds from the checkout until 4.8.0 is on Docker Hub
- `examples/simple.conf` and the basics, network, and Kubernetes demos' agents serve their own metrics through the
  proxy with `agent.metrics.proxyPath`, in-process, where each scraped its own port, `localhost:8083`, as a path; all
  but the Kubernetes demo's, whose chart opens the port for its Service, leave the metrics port off
- `etc/compose/agent.conf`, `examples/federate.conf`, and `examples/prom-agent.conf` serve the agent's own metrics at
  `/agent_metrics` with `agent.metrics.proxyPath`, where each scraped `localhost:8083` as a path; the compose stack's
  agent no longer turns on or publishes its metrics port, `federate.conf` leaves it off, and `prom-agent.conf`, a
  debugging config, keeps it on
- `examples/prom-agent.conf` fetches the proxy's metrics from `PROXY_HOSTNAME` when it's set, as `simple.conf` does,
  so the README's agent container that runs it serves `/proxy_metrics`; it fetched them from `localhost`, the agent's
  own container
- The README's, `llms.txt`'s, and the Docker page's `docker run` examples publish the scrape, admin, and metrics ports
  on `127.0.0.1` only, and those whose agent shares the proxy's Docker network no longer publish the agents' port,
  50051. The Docker page's Production Setup, whose agent is on another host, publishes 50051 with TLS and a token, and
  its Running in the Background examples run on the Basic Usage network. The Quick Start's Docker tab says that Docker
  publishes its ports past the host's firewall, and to add TLS and a token before agents connect over a network you
  don't trust
- `specs/tla/ProxyRegistry.tla` models a consolidated registration taking a path's gone agents off it and a
  registration's removal of the contexts it orphans, with a new invariant, `LabelsOfPathIdentity`, and two flags,
  `DropGone` and `RemoveOrphans`, that bring back the old behavior for TLC to catch. The Monitoring page gives the
  `replaced` reason, the Security and Proxy Configuration pages the pattern rule, and Troubleshooting both new startup
  refusals
- The network demo's Grafana dashboard drops the proxy color overrides on its Disconnects, by proxy and reason, and
  Agents off their primary panels, which matched no series: the first names each series for its proxy and reason, and
  the second for its agent
- The Agent Configuration page has gRPC Settings, Transport Filter, Admin Endpoints, Internal Settings, Log Level, and
  Full Reference sections, as the Proxy Configuration page does, so the agent's `agent.grpc.*`,
  `agent.transportFilterDisabled`, `agent.admin.*`, `agent.internal.*`, and `agent.logLevel` settings, such as
  `agent.grpc.unaryDeadlineSecs` (`--unary_deadline_secs`, `UNARY_DEADLINE_SECS`), have their defaults, options, and
  variables on a configuration page, where the page left them out
- The API docs describe `AgentOptions`, `ProxyOptions`, and `BaseOptions`, which had no description of their own.
  `BaseOptions.logLevel` no longer says an unset level leaves `logback.xml`'s, where an embedded agent's loggers follow
  its application's logging, `EmbeddedAgentInfo.shutdown()` names the agent's dashboard among the servers it releases,
  and `startIfConfigured()` names a `setting()` of `proxy.endpoints` or `proxy.hostname` among the ways its settings
  name a proxy
- The Demos page's Find a Demo by Feature table names, for each feature, the tour parts of the demos that show it,
  each linked to where its demo's page covers it, and the Agent Dashboard, Security, TLS Setup, Agent Configuration,
  Service Discovery, Running in Production, and Monitoring pages link to the demos that show what they describe
- The Ktor, Spring Boot, and Kubernetes demos' tours have a step that reads the setup each teaches: the coffee shop's
  `installPrometheusAgent`, the roastery's starter dependency and `application.yml`, and the charts' values files.
  The Kubernetes demo's `make up` prints its two `helm upgrade --install` commands as it runs them, where it ran them
  out of sight, and its page and README give them, with both values files, in a new The Helm Installs section
- The Ktor demo's `deploy` starts version 1.1 beside 1.0 and leaves 1.0 running, where it stopped 1.0 within a second,
  so 1.0's dashboard showing its paths taken over, and its agent taking them back, could only be told in the past
  tense. `finish-deploy` stops 1.0, starting 1.1 first when no deploy is under way, and `rollback` during a deploy
  removes 1.1, and 1.0's agent takes its paths back. Each prints the agent's own log line, where `deploy` quoted the
  proxy's, which named the old agent. Tour part 4 deploys, rolls back, and deploys to the end
- The Kubernetes demo runs the agent's connection to the proxy with mutual TLS, where its token crossed in plaintext:
  `make up` makes a CA and the two certificates with `openssl`, in `build/tls`, and puts them in the `proxy-tls` and
  `agent-tls` Secrets its values files name. Its new `agent-without-cert` scenario, and tour part 6, start an agent with
  the token but no client certificate, which the proxy refuses during the TLS handshake
- The demos' tours repeat less. The agent dashboard's walkthrough is given in full by the basics demo's part 9 and the
  Ktor demo's part 2, which has a section of its own on the Ktor Demo page; the Spring Boot and Kubernetes dashboard
  parts and the Ktor demo's proxy outage keep what's their own and point to those. The Ktor tour folds its rush and
  broken-machine parts into its Grafana part, which runs one rush and its alert, so it has seven parts, not nine
- The docs site's fifth critique. The Dashboard page is three pages: Proxy Dashboard (the layouts), The Screens Page,
  and Exposing the Proxy Dashboard, with pointer sections keeping the old anchors outside links use. The screens page's
  agents section opens with a warning that every agent showing on a proxy shows its paths, target URLs, scrapes, and
  activity to whoever can read `/screens`, and the Agent Dashboard, Security, Running in Production, Spring Boot
  Starter, Ktor Plugin, and Upgrading pages say so too, with how an agent opts out (`showOnProxy = false`). Onboarding a
  Team is a page of its own, with a check before the restart, the startup errors and rollback, a Helm tab, and checks
  that don't need the dashboard. The Spring Boot Starter page says it runs on Spring Boot 4.0 and later, where it said
  4.2. On a phone, reference tables stack each row and output blocks keep the page's margin; the lightbox caption takes
  the site's colors and font, where GLightbox's and the theme's rules overrode them; HOCON comments are written with
  `//`, which the Scala highlighting colors as comments. Home shows the dashboard with two failing paths, its diagram
  and the site's others sit on the reading column, and Architecture's sequence diagram draws the firewall in the accent.
  The Glossary is grouped and alphabetical, with entries for departed, `gone`, takeover, target URL, the screens page,
  static and discovered paths, and HOCON; Troubleshooting has a 408 heading; the Ktor, Spring Boot, and plain Kotlin
  demo pages group their scenarios as the other demos do; and the CLI Reference links each of its tables from its top
- The docs site's sixth critique. Tab labels are the same on every page (Config file, Command line, Environment, Helm;
  Gradle before Maven), so a choice carries from page to page, and `DocsTabLabelsTest` fails on a label outside that set
  or Maven before Gradle; the TLS page's four qualified tabs are two sets. The dashboard's four tabs are views
  everywhere, and layout means only the screens page's One, Split, and All. A new Upgrading the Proxy and Agents page
  covers which versions work together, the order, what a restart interrupts, the steps and logs per install method,
  going back, and what each release changes. The Quick Start ends with an optional step that shows the reader's path in
  the dashboard's Paths view. Home shows four paths' Path, Status, and History columns from the Basics Demo's Paths
  view, readable in a phone's column, and the
  Proxy Dashboard page opens with its screenshot and a table of the four views, one warning, and the login's session
  details folded away. Every nav section opens an overview page, the Demos section lists all seven demos, TLS Setup sits
  under Security, and the four dashboard pages are grouped under Operate. The older pages read in full sentences;
  Architecture, Security, and Configuration Overview have intros; the CLI Reference's column is Setting; the demo pages'
  and other wide tables stack on phones; screenshots have a frame; the tour-part links have 24px targets; code blocks'
  Copy and Select buttons have names; Onboarding's step 5 shows the agent's side and step 6 leads with the dashboard;
  the Spring Boot Starter page has copyable version pins for Spring Boot 4.0 and 4.1; and the 404 page uses the home
  page's rows. The basics demo's `screenshots.sh` makes the Quick Start's cropped shot and Home's columns with
  `crop_shot` and `excerpt_shot`, new in `bin/screenshots-lib.sh`
- The docs site's seventh critique. Onboarding a Team tabs its steps by how the proxy runs (JAR, Homebrew, Docker,
  Helm), as the Quick Start and Upgrading do, with each method's restart, checks, and rollback; Docker recreates the
  container, since `docker restart` doesn't load a new variable, and the token is read from a private file. Upgrading's
  `NEW=` and `OLD=` lines and the Kubernetes demo's Helm commands run when pasted, and nothing stops the proxy before
  its download or pull has worked. The Embed overview, Embedded Agent, Ktor Plugin, and Spring Boot Starter pages say
  where to get a proxy, Embedded Agent says when not to embed and points to the plugin's and the starter's pages, whose
  sentences are shorter, as are Home's, the Quick Start's, Onboarding's, and Upgrading's. The Quick Start's step 6 says
  the restart is expected, its 408 entry says what to check, and its Next Steps lead to sharing the dashboard. Nav
  labels match page headings, Configure opens like the other overviews, the proxy's endpoint is Prometheus Service
  Discovery with its own icon, and pointer sections are out of the contents lists, their anchors kept. Every flowchart
  draws the firewall and the product as Home's does, Troubleshooting uses status pills and an output block, every page
  that ends in a list of links calls it Next Steps, and the 404 page's settings row goes to the CLI Reference
- The docs site's eighth critique. Troubleshooting opens with a From the Dashboard index, from each status, tag, and
  Activity event the dashboards show to the section that explains it, and its first steps restart nothing: it says that
  turning on the dashboard, admin, or metrics restarts the proxy, and the production checklist turns admin and the
  dashboard on ahead of time; its version history is folded away. The Proxy Dashboard page says what a failing row
  means, and the dashboard pages link to Troubleshooting. Embedded Agent leads with the in-process registry, and it, the
  Ktor Plugin, and the Spring Boot Starter end in a first scrape (the agent's log, a `curl` through the proxy, the
  scrape job); the Embed overview holds the You Need a Proxy rows. The Quick Start names node_exporter, follows the
  agent's log with what to do if it can't connect, and tabs Verify. Upgrading folds what each release changes into step
  1, so the steps come first, and its Docker upgrade and rollback have commands. Agent and Proxy Configuration open with
  an index of their sections. The Proxy Dashboard and Basics Demo pages show excerpts of the rows they describe, legible
  on a phone, with the whole view in the lightbox, as Home's excerpt now has; the basics demo's `screenshots.sh` makes
  them, with `stack_shot`, new in `bin/screenshots-lib.sh`. No heading splits a word on a phone, a code block that
  scrolls sideways shades its cut edge, the contents and back-to-top buttons have an opaque ground, code line numbers
  and the other scheme's screenshot links are hidden from screen readers, the nav's section toggles are named buttons,
  and Onboarding explains path patterns where it first uses one
- The docs site's ninth critique. Upgrading, Onboarding a Team, and Exposing the Proxy Dashboard open with what the
  change does, how to check it, and how to go back, or a checklist of what to set, with the reasoning after it;
  Upgrading shows the current release's breaking changes in an open warning. The sidebar lists Demos after Operate.
  Home's Next Steps link the Embed overview, its dashboard excerpt has a section, When a Scrape Fails, and its section
  rules stop at the text's edge. Code in a heading reads at the heading's size, body text doesn't leave a word alone on
  its last line, an excerpt's caption starts at its left edge, the Production checklist's boxes can be ticked, and
  Troubleshooting links its dashboard terms to the Glossary. The Basics Demo opens with a flow line in place of its
  diagram and shows excerpts of its Grafana and Paths screenshots, which its `screenshots.sh` makes
- Each demo's guided tour links every part to the section of its demo's page that covers it, the one the page's What
  This Demo Shows table links it to, and a step that explains a setting links to the page that covers setting it up.
  The tours and their pages were checked against the demos and the dashboards: a step that sent the reader to a list
  shown only once an agent is clicked says to click it, one started on its own (`make tour PART=<n>`) no longer leans
  on an earlier part, and the names of views, panels, Prometheus's scrape pools, and timings match what the demos
  show. `make up` and `make status` say how to take the tour, where they said to start a demo already running, and
  every demo's page says `make up` builds from the checkout until its release is on Docker Hub. The plain Kotlin
  demo's part 4 starts three ovens first when fewer than two run, and links to where its page tells of scaling in,
  not of scaling out. The demo READMEs link the Screens Page, not the Dashboard page's old anchor for it
- Every demo's page, and the nginx, Spring Boot, and plain Kotlin demos' READMEs, say an agent's tab on the screens
  page is marked with a signal, as the tours and the other READMEs do
- The docs, the demo tours, and the READMEs call an agent's dashboard direct, on the agent's own port, or relayed, on a
  proxy's screens page through the agent's connection. Agent Dashboard compares the two, what each needs, whose login
  guards it, and what each shows while the agent isn't connected or is failing over, and the Glossary defines both
- `examples/agent.conf`, a starting point for an agent: the Quick Start's proxy and endpoint, and the agent's side of
  the Pre-Flight Checklist, with admin, its metrics through the proxy, and its relayed agent dashboard on, and a
  standby proxy, discovery, TLS, and a direct agent dashboard left to fill in. The Quick Start's JAR and Homebrew tabs
  offer it as a `curl` download, pinned to the release's tag, and a spec keeps its proxy and endpoint the Quick
  Start's
- Running in Production's systemd steps download `examples/proxy.conf` and `examples/agent.conf` to start each
  service's config, Agent and Proxy Configuration show them as their Full Example, and the README and `llms.txt`
  list them
- `examples/simple.conf` and `examples/prom-agent.conf` turn on the proxy's dashboard, on `127.0.0.1`, with relayed
  agent dashboards, so a first run opens the screens page at `http://localhost:8094/`
- `examples/proxy.conf`, a starting point for a production proxy: the settings Running in Production's Pre-Flight
  Checklist asks for, its dashboard with relayed agent dashboards included, with agent identities, TLS, and service
  discovery left to fill in, and its secrets read from the environment; the Example Configs page shows it, and the
  checklist links it
- `examples/cloud-proxy` turns on the proxy's dashboard, with relayed agent dashboards, behind a login from
  `DASHBOARD_PASSWORD` in its `.env`, and publishes it on the VM's loopback only, reached with an SSH tunnel; the
  example configs that turn on the dashboard, metrics, or admin name the port each listens on
- The Agent Dashboard page shows its Connection, Activity, and Settings views, with the Basics Demo's agent-east, the
  first two with its proxy stopped, where its only screenshot was the Paths view. The demo's `bin/screenshots.sh` takes
  them with the rest
- The README links the Screens Page, Exposing the Proxy Dashboard, and Debugging an Embedded Agent pages, where it
  linked the sections the Dashboard and Embedded Agent pages held before they were split

### Dependencies

- Update grpc 1.85.1 → 1.86.0 and common-utils 5.3.0 → 5.4.0, which is built against it, so embedders get every
  grpc-java module at one version transitively. grpc 1.86.0 still brings Netty 4.2.17.Final, protobuf-java 3.25.9, and
  is tested with netty-tcnative 2.0.81.Final, so the Netty, protobuf, and tcnative pins are unchanged
- Update Ktor 3.6.1 → 3.6.2, the version common-utils 5.4.0 is built against
- Update Gradle 9.9.2 → 9.9.3
- Update Lincheck 3.7 → 4.0, for the `*LincheckTest` specs only
- Update the docs site's Python lock (`website/uv.lock`): Zensical 0.1.2 → 0.1.3 with its theme, zensical-ui 0.0.42 →
  0.0.43, pymdown-extensions 13.1 → 13.1.2, backrefs 8.3 → 8.3.1, PyYAML 6.0.3 → 6.0.4, watchdog 7.1.0 → 7.1.1,
  platformdirs 4.14.7 → 4.14.8, and certifi 2026.10.23 → 2026.11.20
- Drop mkdocs-material from the docs site's Python dependencies (`website/pyproject.toml` and `website/uv.lock`), and
  with it MkDocs and the 19 other packages only it brought, such as requests and watchdog: the site stopped using it
  once `zensical.toml` no longer configured `pymdownx.emoji` (#609), and Zensical builds, serves, and reloads without it

## [4.7.0] - 2026-11-24

### New Features

- The agent can serve a dashboard of its own, on its own port (`agent.dashboard`, the `--dashboard*` flags and
  `DASHBOARD_*` variables, default port 8095), off by default. It shows what the proxy's dashboard can't: the agent's
  connection, with the last error from each proxy endpoint while it can't connect; every path, configured or
  discovered, as registered, retrying, refused, or pending, with the proxy's reason for refusing one and when it's tried
  again; each path's metric filter and what it has dropped; the discovery file and how its last read went; and the
  settings the agent resolved, a token or key only as set. It takes the proxy dashboard's login
  (`agent.dashboard.password`), Host and Origin checks, and session cap, and an embedded agent turns it on with
  `EmbeddedAgentConfig`'s `dashboard(port, host)` and `dashboardLogin(password, username)`. A dashboard port that's
  taken fails the agent's start, as a taken admin or metrics port does: a standalone agent exits with status 1, and
  an embedded agent's start throws, with the ports it had opened released
- The agent's dashboard shows each path's recent scrapes as the agent saw them (`agent.dashboard.pathHistorySize`,
  default 20): a strip of results on each path, and a Recent scrapes list with the target's status, the fetch's
  duration, the body's size before and after the filter, whether it was gzipped and chunked, and the reason a scrape
  failed. A Scrape now button (`agent.dashboard.scrapeNowEnabled`, on by default) fetches a path's target from the
  agent at once, whether or not the proxy has the path, and shows the start of the body after the filter; it is counted
  in no metric and kept out of the path's history
- The agent's dashboard has an Activity view of what happened to the agent (`agent.dashboard.activityLogSize`, default
  500 lines, in memory): connected, disconnected with why, connect failed, failed over and back, paths registered,
  refused with the proxy's reason, and unregistered, the discovery file failing or skipping entries, and a filter
  letting a scrape through unfiltered. A burst of like events is one line, and so is the same event repeated, so a long
  outage stays one line; a page showing the view updates as each line is added. An error, here and in the dashboard's
  other views, shows as the first line of its message, cut at 200 characters (a gRPC status from nginx can carry its
  whole HTML error page); the agent's log keeps all of it
- The agent's Helm chart turns on the agent's dashboard with `dashboard.enabled` (port 8095, on the pod's loopback,
  `dashboard.host`, and off the Service, so reached only with `kubectl port-forward`), with a login from
  `dashboard.login.existingSecret`
- Both dashboards have a Settings view (`/dashboard/settings`) of every setting the process resolved, in groups: the
  proxy's listeners, agent authentication with each identity's path globs, TLS, scrape and agent limits, gRPC server
  settings, service discovery, dashboard, admin, metrics, tracing, and logging, and the agent's proxy connection,
  scraping, paths, TLS, and the same services. A token, a password, or a PEM shows only as set, and a `-D` override only
  its key. The agent's settings move to it from the bottom of its Connection view
- Both dashboards have a theme picker at the end of the top bar: three buttons, light, dark, and auto, the default,
  which follows the system's light or dark setting. The browser keeps the choice for each dashboard and applies it
  before the page draws, and the login page uses it too
- An embedded agent can serve its host's metrics in-process: `EmbeddedAgentConfig`'s `source(path, source)` takes a
  `MetricsSource`, which the agent asks for each scrape in a text format Prometheus accepts, for the families it names
  with `name[]`, so the app needs no metrics endpoint, port, or credentials for the agent. The scrape timeout,
  `http.maxContentLengthMBytes`, and the path's filter apply as to a URL, and the path's target shows as `in-process`
- An embedded agent takes a few lines in a plain program: `source(path, registry)` serves a `PrometheusRegistry`
  in-process, and `MetricsSource.of(registry)` gives the same source, with no dependency for the app to add
  (`prometheus-metrics-model` is at compile scope in the agent's POM); `fromEnvironment()` reads `PROMETHEUS_PROXY`,
  `PROMETHEUS_AGENT_TOKEN`, `PROMETHEUS_PROXY_CERT`, and `PROMETHEUS_PROXY_AUTHORITY` (default `prometheus-proxy`),
  which the agent itself never reads, and a proxy or certificate from them that the agent can't use fails the start
  with an error naming the variable; and `startIfConfigured()` starts the agent only where a proxy is set, which
  `namesProxy()` tells, and otherwise, or when the start fails, logs why and returns null, so the app keeps running,
  with an optional `onFailure` for the reason. `EmbeddedAgentInfo` is `AutoCloseable`, so
  `startIfConfigured().use { … }` runs the app with its agent or without it. The Ktor plugin and the Spring Boot
  starter serve their registry and start their agent the same way
- An agent can serve its own metrics through the proxy, at a path of its own, read in-process, with no metrics port:
  `agent.metrics.proxyPath` (`--metrics_proxy_path`, `METRICS_PROXY_PATH`), with the path's labels in
  `agent.metrics.proxyPathLabels`. An embedded agent sets them with `agentMetricsAt(path, labels)`, and the Spring Boot
  starter and the Ktor plugin with `metrics-proxy-path` and `metrics-proxy-path-labels`. A standalone agent's path
  serves its JVM metrics too, as its port does; an embedded agent's serves its `agent_*` series alone, and a source of
  the default registry then leaves them out, so each series is served once. The agent's dashboard shows the path in
  its Settings view
- A Spring Boot starter, `com.pambrose:prometheus-proxy-spring-boot-starter`, released with the agent at its version:
  with a proxy set, by `prometheus-proxy.agent.proxy`, a customizer, or `PROXY_HOSTNAME`, a Spring Boot 4.2 app, or a
  4.0 or 4.1 app that sets `kotlin-coroutines.version` and `prometheus-client.version` to the agent's, runs an
  embedded agent that starts and stops with it, serves the app's `PrometheusRegistry` bean in-process at
  `/<spring.application.name>_metrics`, and reports its connection as Actuator's `prometheusAgent` health component.
  Its other `prometheus-proxy.agent.*` properties map onto `EmbeddedAgentConfig`'s settings, and a
  `PrometheusProxyAgentCustomizer` bean changes them in code
- A Ktor plugin, `com.pambrose:prometheus-proxy-ktor`, released with the agent at its version:
  `install(PrometheusProxyAgent)` runs an embedded agent that starts once the app's modules load, where its settings or
  `PROXY_HOSTNAME` name a proxy, begins stopping when the server stops accepting connections, and serves the
  `PrometheusRegistry` it's given in-process at its `path`. Its settings come from `prometheus-proxy.agent` in
  `application.conf` or `application.yaml`, by the starter's property names, and from the install block, whose
  `agent { }` takes `EmbeddedAgentConfig`'s builder; the running agent's `EmbeddedAgentInfo` is
  `application.prometheusProxyAgent`
- The spring-boot demo's roastery runs its agent with the starter, from `application.yml`, in place of its own
  lifecycle, settings, health, and Spring Security classes, and no longer exposes `/actuator/prometheus`
- The Ktor demo's coffee shop runs its agent with the Ktor plugin, which reads its Micrometer registry in-process,
  in place of its own lifecycle code, and no longer serves `/metrics`, its Basic Auth, or `METRICS_USER` and
  `METRICS_PASSWORD`; `./demo.sh peek` shows the app has no `/metrics`. It reads its proxy's settings with
  `fromEnvironment()` and serves the agent's own metrics with `agentMetricsAt`, without `METRICS_ENABLED` or port 8083
- Every demo turns on its agents' dashboards, but for the nginx demo's 4.6.0 agent and the plain Kotlin demo's ovens,
  which listen on no port, and shows the agent's side in its tour; the basics demo adds `proxy-down` and `proxy-up`,
  the spring-boot demo `proxy-stop` and `proxy-start`, and the kubernetes demo `agent-dashboard`, which port-forwards to
  the agent's dashboard
- The proxy counts more of what happens to its agents: `proxy_agent_disconnects_total` (by `reason`: eviction,
  termination, stream_terminated), `proxy_agent_connect_refusals_total`, `proxy_agent_auth_failures_total`,
  `proxy_path_rejections_total` (every refusal, by `cause`), `proxy_binding_mismatches_total`, and
  `proxy_late_scrape_results_total`; `proxy_scrape_queue_wait_seconds`, the time a scrape waits for its agent's stream;
  `proxy_dashboard_logins_total` and `proxy_dashboard_sessions`; and `proxy_build_info`, by `launch_id` and `version`.
  A scrape that throws now counts in `proxy_scrape_requests_total` as `internal_error`
- The proxy's Grafana dashboard has panels for them (queue wait, disconnects by reason, Security & Rejections, and the
  dashboard's logins), `grafana/alerts.yml` adds ProxyAgentAuthFailures and ProxyPathRejections, and the basics and
  network demos' dashboards show disconnects, path rejections, and queue wait
- The agent counts what happens to its connection and paths: `agent_connected` and `agent_proxy_endpoint_index`,
  `agent_disconnects_total`, `agent_endpoint_advances_total`, `agent_heartbeats_total` (by `outcome`),
  `agent_path_rejections_total` (every refusal, by `cause`), `agent_paths` (by `source`),
  `agent_discovery_reconciles_total` and `agent_discovery_last_success_timestamp_seconds`, `agent_scrape_retries_total`,
  `agent_filter_fail_open_total`, `agent_scrape_queue_wait_seconds`, `agent_dashboard_logins_total` and
  `agent_dashboard_sessions`, and `agent_build_info`. `agent_connect_count_total` gains `type="rejected"`, a
  registration the proxy refused
- The agents' Grafana dashboard has panels for them (connected and failover, heartbeats, retries and filter fail-open,
  Paths & Discovery, queue wait, and the dashboard's logins), `grafana/alerts.yml` adds AgentDisconnected,
  AgentDiscoveryFailing, and AgentNotOnPrimary, the network demo's dashboard shows agents off their primary and its
  alerts add NetworkAgentNotOnPrimary, and the Ktor demo's dashboard shows whether the coffee shop's agent is
  connected
- The project has a logo, a suspension bridge in Prometheus orange (`website/prometheus-proxy/docs/images/logo.svg`,
  and `favicon.svg`, its cut for 16px): in the README's title, the docs site's header and tab icon, and both
  dashboards' tab icon, top bar, and login page
- Each dashboard's top bar and tab title say which process it is: `Proxy: <host>:<port>`, the host's name as the
  machine gives it and `proxy.http.port`, or `Agent: <name>`, `agent.name`. A name past 48 characters is cut with an
  ellipsis and shown whole in its tooltip. The tab titles read `prometheus-proxy` and `prometheus-agent` before, the
  same for every proxy and agent
- Each scrape is a Zipkin trace of its own: the proxy's `scrape` span, a `forward` span for each of the path's agents,
  annotated when the request reaches the agent's stream, and the agent's `fetch` span of the target, which joins the
  trace through `ScrapeRequest`'s new `trace_context`. The `scrape` span names the client that scraped as its remote
  endpoint, the `forward` span the time the request waited in the agent's queue (`queue.wait_ms`), and the `fetch`
  span the agent's retries and the lines the path's filter dropped. Tracing showed only connections and
  registrations, since scrapes ride long-lived streams
- `proxy.internal.zipkin.sampleRate` and `agent.internal.zipkin.sampleRate` (default 1.0) set the share of traces each
  side keeps, scrapes and gRPC calls alike, 0 or 0.01 to 1; the agent follows the proxy's decision for a scrape. The
  Settings view shows the rate
- The agent and the proxy keep their gRPC streams open with a keepalive after 30 seconds without a message, so a
  reverse proxy's idle timeout, such as nginx's default 60 seconds, no longer cuts off an agent every minute, scraped
  or not, and briefly drops its paths. The new `proxy.internal.streamKeepAliveSecs` sets the interval for both
  directions; 0 turns keepalives off. Each sends them only to the other once it says it takes them, so with an agent
  or a proxy from 4.6.0 or earlier, nginx's timeouts still need raising
- An nginx demo, in `demos/nginx`: the proxy behind nginx, which ends the agents' TLS, with an agent of this release and
  one of 4.6.0, and Prometheus. `./demo.sh` swaps nginx's stream timeouts (`nginx-stock`, `nginx-long-timeouts`,
  `nginx-short-timeouts`), lists the old workers a reload leaves (`nginx-workers`), sets `worker_shutdown_timeout`
  (`nginx-shutdown-timeout`), changes the proxy's keepalive interval (`keepalive`), and fronts the dashboard with
  nginx, without and with what its WebSocket needs (`dashboard-stock`, `dashboard-upgrade`, `dashboard-host`). Its
  ports are 500 above the basics demo's
- A plain Kotlin demo, in `demos/plain-kotlin`: a bakery whose ovens are plain Kotlin programs with no framework or
  HTTP server, taking orders from a Redis queue, each with the agent embedded in its `main`, beside the proxy,
  Prometheus, and Grafana. Each oven is a Prometheus target of its own through the proxy's service discovery.
  `./demo.sh` shows an oven listening on no port (`sockets`), its metrics and its agent's at their own paths
  (`metrics`), a rush (`rush`) that more ovens clear (`scale`), and ovens with no proxy, a bad certificate, or a wrong
  token that bake all the same (`no-proxy`, `bad-cert`, `wrong-token`). `make plain-kotlin-demo-check`, in CI's
  `consumer-check` job, builds it against the checkout. Its ports are 600 above the basics demo's
- The proxy's and the agent's dashboards can require a login: set `proxy.dashboard.password` or
  `agent.dashboard.password` (`DASHBOARD_PASSWORD`) and a browser gets a login page, styled after Grafana's, with the
  logo and "Prometheus Proxy" over the dashboard's name, and the username `proxy.dashboard.username` or
  `agent.dashboard.username` (`DASHBOARD_USERNAME`, default `admin`). A login starts a session, kept in memory, that
  ends after 24 hours idle, 7 days, or Log out, an exit icon in the top bar, and a page left open stops getting updates
  when its session ends; a script sends the login as HTTP Basic Auth instead, which a browser's request
  (`Sec-Fetch-Mode`) can't. After 10 wrong logins from one address within a minute, or 100 in all, logins are refused
  with a 429 for up to a minute. Neither setting has a command-line flag, and the password is never logged. The proxy
  and the agent refuse to start with an empty username, a colon in it, or a control character in either, and log a
  wrong login at WARN at most once a minute per address. The dashboards serve plain HTTP, so the docs say to put TLS in
  front of them. Both Helm charts take the password from a Secret, `dashboard.login.existingSecret`

### Bug Fixes

- A path's labels kept up to about 16 times their size on the proxy: the entry kept them as sent and parsed, so within
  `maxLabelsSizeBytes`, 8 KiB of one-character labels kept about 130 KiB a path, and a few thousand registrations on
  one connection, a fraction of its quota, could exhaust the Helm chart's proxy heap. The entry keeps them once,
  parsed, at most `maxLabelsPerPath` of them, about 28 KiB a path at worst with the defaults, and the dashboard's links
  read them without parsing every path's labels again on each collect
- A gRPC call whose trace headers said sampled or debug was traced by the proxy whatever
  `proxy.internal.zipkin.sampleRate` said, 0 included, so any caller could have every call it made traced, heartbeats
  too. The proxy now decides each call it serves by its own rate, and still joins the caller's trace
- A `forward` span whose scrape timed out while the proxy was sending the request, to an agent that had stopped
  reading, lost its `queue.wait_ms` tag. The proxy now tags the span before the send, and annotates `sent to agent`
  only while the scrape still waits for its result
- The proxy's warnings that an agent nears `maxPathsPerAgent`, or an identity `maxAgentsPerIdentity`, came again each
  time the count climbed back to 80%, as when an agent's discovery file churns or a fleet's agents reconnect one at a
  time. Each now comes once, and again only after the count falls below 70%, as `maxPathsPerIdentity`'s does
- An embedded agent whose app's dependency management sets kotlinx-coroutines below 1.11.0, or the Prometheus Java
  client below 1.7.0, as Spring Boot 4.0 and 4.1 do, failed once it ran, with a `NoSuchMethodError` or an
  `ExceptionInInitializerError`, and the app ran on with an agent that never served. It now refuses to start, with a
  message naming the Spring Boot property that sets each
- The dashboard's Scrape now result said only "404 Not Found" when it refused a path that isn't registered, rather than
  why: the scrape port's handler that gives a bare 404 its status line as a body replaced every 404's body. It now
  fills in only a 404 that has none
- `EmbeddedAgentConfig.toString()` showed a token or a PEM that `setting()` set under a key in another case, such as
  `agenttoken` or `tls.privatekeypem`, which Spring Boot gives a map key read from an environment variable. It now
  matches a secret's key in any case
- An agent whose path another agent took over, without consolidated mode, is now told. Its dashboard showed the path
  registered for as long as the other agent held it, and once that agent left, the path went unserved until the
  displaced agent reconnected, which a failed rolling deploy's old version never did. It now shows the path `retrying`,
  taken over by the other agent, in its log and Activity view too, and takes the path back within seconds of no agent
  serving it, without reconnecting, never while the other agent serves it, even after a reconnect of its own, such as
  a reverse proxy's idle timeout causes. Its attempts count in the rejection metrics as the new cause
  `held_by_another_agent`. The proxy tells it on a stream of its own, which sends a keepalive every 30 seconds so a
  reverse proxy such as nginx doesn't close it. Agents and proxies predating this behave as before
- A connection that closes before its transport is ready, such as a port probe or one that fails its TLS handshake, no
  longer has Netty log a `NullPointerException` at WARN from the proxy's transport filter (seen behind Railway's TCP
  proxy); the proxy logs it at DEBUG
- The proxy logs a refused agent token at WARN, naming the host and whether the token was unknown or missing, at most
  once a minute for each host; it reached only the dashboard's activity feed, which is often off. The agent logs a
  connect failure that persists at WARN again every 10 minutes, without the stack trace, where it logged one only on
  its first attempt and then reconnected at DEBUG
- The docs site is served at https://prometheus-proxy.com: each page's canonical link and the sitemap name it, the 404
  page loads its stylesheet and script, and the links to the site from the README, `llms.txt`, `SECURITY.md`, the
  demos, the Helm charts, the cloud-proxy example, and the Homebrew formula follow it
- A hovered row in a dashboard's list of agents or paths showed its address line at 4.18:1 (light) and 4.30:1 (dark)
  against the hover's ground, under WCAG AA's 4.5:1; it now steps up to the secondary ink, at 6.14:1 and 6.28:1
- A dashboard with a login woke its push loop on every Log out, which needs no login, whether or not it named a
  session, so anyone who could reach the port could make it collect a snapshot and push to every open page once per
  request. Log out now closes its own session's pages itself, and one naming no session does nothing
- Closing a dashboard page whose browser had stopped reading, at Log out or as its session expired, waited for that
  connection in the shared push loop, so every other page stopped updating while still showing **live**. A page is now
  closed without waiting, and given up on, freeing its `maxSessions` slot, if it hasn't taken the close within 5
  seconds
- A dashboard page that stopped reading stayed open once its 32-frame outgoing buffer overflowed, since Ktor's pinger
  then stops without closing it, holding a `maxSessions` slot and rendered for on every push. It's now closed at the
  first push that fails
- A collect that threw ended a dashboard's push loop for good, printed to stderr, so no page was pushed to again until a
  restart while each still showed **live**. It's now logged at ERROR, once for a run of failures, and the loop pushes
  at its next change or tick
- A dashboard's pages, its login page aside, could be framed by another site's page, which could steer a viewer's
  clicks onto Scrape now or Log out, and with a login set, a page behind it could stay in the browser's cache after Log
  out. Every dashboard response now refuses framing (`Content-Security-Policy: frame-ancestors 'none'` and
  `X-Frame-Options: DENY`), so no page can embed a dashboard, and with a login set, every response but the versioned
  scripts and icons carries `Cache-Control: no-store`
- A dashboard logged every request it refused for its `Origin` or `Host` header at INFO, with the header whole and
  unescaped, so anyone who could reach its port, with no login, could write terminal escape sequences into the proxy's
  or agent's log as fast as they sent requests. It now logs the header cut to 270 characters with its control
  characters escaped, at INFO at most once a minute for each address, and at DEBUG otherwise
- The dashboards' search matched a path without the slash its row shows, so `/payments_metrics`, as the table,
  Prometheus, and the copied proxy URL write it, found nothing on the proxy's Paths and Activity views or the agent's
  Activity view; and the proxy's matched an agent not yet registered by its placeholder, `Unassigned`, rather than the
  `(registering…)` its row shows. Each now matches what the row shows
- The proxy dashboard's detail pane for an agent that had gone named it by its internal id (`Agent 17 is no longer
  connected`), which no other view shows. It now names the agent as the other views did, from the newest activity line
  or scrape that names it, and otherwise says "The selected agent"
- An agent's detail on the proxy's dashboard counted down to its eviction with `proxy.internal.staleAgentCheckEnabled`
  off and the transport filter on, when no agent is evicted, and read `evicted in 0s` for as long as an idle agent
  stayed. It now shows the countdown only while the check runs
- The discovery entries the agent skips, which its debug page and dashboard read from other threads, are now published
  to them safely
- An agent started from its constructor's `initBlock`, as `Agent(options) { startSync() }` starts one, threw a
  `NullPointerException` in place of a startup failure, such as an admin or metrics port already in use, and left its
  gRPC channel and HTTP client cache open. It now throws the failure and releases them
- An app that failed after starting an embedded agent, without stopping it, never exited: the agent's thread kept the
  JVM running, with the agent connected. A Ktor app with the plugin whose port was taken did so, since Ktor starts the
  app, and the agent with it, before it binds the port. An embedded agent's thread is now a daemon, so the app exits
- An embedded agent whose start took over 30 seconds threw a `TimeoutException`, which `startIfConfigured()` reported
  as the agent staying off, but went on starting, then connected and served its paths with nothing able to stop it,
  and kept the app's JVM from exiting. It now stops as soon as its startup ends, without connecting, and the start
  throws an `IllegalStateException` that says so, with the `TimeoutException` as its cause
- An agent with one proxy endpoint that lost its proxy tried again every `agent.internal.reconnectPauseSecs`, but each
  try failed at once while gRPC waited out its own connect backoff, which grows to 2 minutes, so after a long outage
  the agent reconnected up to 2 minutes after the proxy was back. Each try after a failed one now dials the proxy, so
  the agent reconnects within seconds
- Results a scrape finished just before the agent's connection to the proxy ended, as on a proxy restart, could count
  in `agent_scrape_result_count_total` as neither sent nor `dropped`; they now count as `dropped`, and the agent no
  longer logs an ERROR with a stack trace for such a disconnect
- The Spring Boot demo's roastery starts without Spring Boot's build info, as from an IDE's build, showing its version
  as `unknown`; its status page labels its roasted stock `Roasted stock:`; and it roasts the origins in a fixed
  rotation, so their graph lines no longer cross. `RoasteryAgentTest` stops the agent before the proxy, so a passing
  run no longer logs a reconnect's stack trace

### Behavior Changes

- The new `proxy.internal.maxLabelsPerPath` (default 64) refuses a path whose labels hold more labels, as
  `INVALID_PATH`, which the agent doesn't retry. Every label counts, those service discovery leaves out included, and
  labels that aren't a JSON object hold none. `0` turns it off, and a negative value fails startup
- The new `proxy.internal.maxPathsPerIdentity` (default 100000) limits the paths the agents of one auth identity hold
  together, whatever the transport filter, and refuses more as `PATH_LIMIT_REACHED`, which the agent doesn't retry:
  `maxPathsPerAgent` counts one connection, and an identity could open any number, each with a fresh quota. With agent
  auth off, or on the legacy `agentToken`, every agent shares one identity, so the limit is a total. A takeover from an
  agent of the same identity leaves the count as it was, so a redeploy at the limit still registers. The proxy warns
  at 80%, once until the count falls below 70%. `0` turns it off, and a negative value fails startup
- A path's entry keeps its labels only as the proxy parsed them, those with a string, number, or boolean value, so the
  dashboard's agent panel and `/debug` show them as compact JSON, without the ones it never used
- A scrape the proxy dashboard's Scrape now makes no longer counts in the agent's `agent_filter_lines_dropped_total`
  and `agent_filter_bytes_saved_total`, or in the lines and bytes the agent's dashboard shows a filter dropping: like
  the `agent_scrape_*` metrics, they count only Prometheus's scrapes
- `proxy_connect_count_total` and `proxy_heartbeat_count_total` count only the connects and heartbeats the proxy
  accepts, `proxy_eviction_count_total` only an eviction that removed the agent, and
  `proxy_chunked_transfers_abandoned_total` also a transfer whose scrape ended first, at a timeout or when Prometheus
  hung up
- `agent_connect_count_total{type="success"}` counts a connect once the proxy has registered the agent, rather than as
  the connection opens, and `agent_scrape_result_count_total` counts a result as sent once gRPC takes it to send, and
  as `dropped` when the connection ends first
- The published agent no longer brings Logback (`ch.qos.logback:logback-classic`, at runtime scope), which displaced an
  embedding app's own SLF4J provider: Spring Boot failed to start an app on Log4j2, or ignored its Log4j2 config. The
  fat JARs and the images still run with it. An app that logged only through the Logback the agent brought adds its
  own, and `agent.logLevel` sets a level only through Logback, warning otherwise
- The agent reads `DASHBOARD_ENABLED`, `DASHBOARD_PORT`, `DASHBOARD_PATH`, `DASHBOARD_HOST`, `DASHBOARD_USERNAME`,
  `DASHBOARD_PASSWORD`, and `METRICS_PROXY_PATH`, which through 4.6.0 only the proxy read, or nothing did. An agent
  whose environment sets them, such as one sharing the proxy's, now opens its dashboard, on port 8095 unless
  `DASHBOARD_PORT` names another, or serves its metrics at that path, and a value it can't parse, such as an empty
  `DASHBOARD_PORT`, or a dashboard port that's taken, fails its start
- `sendHeartBeat` calls are no longer traced
- A JVM `Error`, such as an `OutOfMemoryError`, in an agent's connection to the proxy (its streams, heartbeat, path
  registrations, or discovery) stops the agent, as one in a scrape already did. It ended only the connection, and the
  agent reconnected and ran on in whatever state the `Error` left it in
- The unimplemented `internal.zipkin.grpcReportingEnabled` setting is removed; a config that sets it still loads
- `BuildConfig.BUILD_TIME` and the release date the version and the dashboards show are the time of the commit the
  build is from, not of the build, so every build of a commit is the same
- The proxy logs an unregister it can't apply, for a path that's gone or that another agent now holds, at INFO rather
  than ERROR: after a takeover, the displaced agent unregistering the path is expected. An agent waiting on the path
  also stops waiting, so it isn't told the path is free
- An agent the proxy refuses for its token logs one ERROR line, without a stack trace, that names where the token is
  set, rather than a WARN with one; repeats log at DEBUG, with a reminder at ERROR every 10 minutes while it lasts
- An agent started embedded, with `startAsyncAgent()` or `EmbeddedAgentConfig`, runs on a daemon thread, so it no
  longer keeps the JVM running: a program whose `main()` only starts one and returns now exits. With its admin or
  metrics port on, those ports' servers still keep the JVM running. The standalone agent, and `startSyncAgent()`, are
  unchanged
- An agent started embedded, with `startAsyncAgent()` or `EmbeddedAgentConfig`, registers no JVM shutdown hook, which
  on SIGTERM stopped it at the same time as its host's own hooks, in no set order. Its host stops it, as the Ktor plugin
  and the Spring Boot starter do; one its host never stops ends with the JVM, without a graceful stop. The standalone
  agent keeps its hook
- The proxy and agent log less at INFO as they start and stop (common-utils 5.3.0): their services' setup steps and
  their starting and stopping transitions log at DEBUG, and the shutdown hook's two lines go to the log, not stderr
- The embedded demo is the Ktor demo, in `demos/ktor`, since the Spring Boot and plain Kotlin demos embed the agent
  too: its page is Ktor Demo, whose old address sends the reader there, its port variables are `KTOR_DEMO_*`, its
  alerting rules `prometheus/ktor-alerts.yml`, and its build check `make ktor-demo-check`
- The proxy's Helm chart has its dashboard listen on the pod's loopback, as the agent's does (the new `dashboard.host`,
  default `127.0.0.1`, set as `DASHBOARD_HOST`), so only `kubectl port-forward` reaches it: on every interface, any pod
  in the cluster could open it at the pod's address, though its port isn't on the Service. A dashboard published
  through a Service or an Ingress of your own needs `dashboard.host: 0.0.0.0`, and a login. The chart's notes warn when
  the dashboard is on and `dashboard.host` isn't a loopback address
- `etc/compose/proxy.yml` and the Docker page's Compose example publish their ports on `127.0.0.1` only, and no
  longer publish the agents' gRPC port, 50051, which their agent reaches over the compose network: published on every
  interface, they let anyone who could reach the host register an agent without a token, read every path's metrics,
  and call the admin endpoints. An agent on another host needs 50051 published, with a token and TLS, as the Cloud
  Platforms page's compose file does

### Build & Tooling

- The Spring Boot starter's tests also run under Spring Boot 4.0's last release (`oldestSpringBootTest`, which `test`
  runs), with kotlinx-coroutines and the Prometheus client set as the starter's page says, so a change the oldest
  Spring Boot it supports can't run fails the build
- `make consumer-check` fails when Logback resolves for the agent alone, a Ktor app with the Ktor plugin, or a Spring
  Boot app with the starter (its new `spring-boot-starter` profile)
- `make helm-lint` fails when either chart, with its dashboard on, doesn't have it listen on the pod's loopback by
  default, and `DocsExamplesTest` when a compose file (`etc/compose`, a demo's) or a compose snippet in the docs
  publishes a port on anything but `127.0.0.1`
- A demo's `make up` runs the release the docs give only once its images are on Docker Hub, and builds the proxy and
  agent from the checkout until then, so `make up` on `master` works from a version bump until the release is out,
  and no demo changes on release day: `NEEDS_RELEASE_AFTER` names the newest release that lacks what the demo shows
  (4.6.0 in every demo), and `make release-check` refuses a release while any demo's value isn't below the version,
  or can't be read
- `make release-check` requires both changelogs' sections for the version to be dated the day it runs, and its
  stale-version check now catches the docs' `raw.githubusercontent.com` links at the previous release's tag, the Quick
  Start's JAR release links, and the Spring Boot demo's `prometheus-proxy.version`. Its checks of the checkout are
  targets of their own (`_check-changelogs`, `_check-version-files`, `_check-demos-pull-release`), which
  `ReleaseCheckTest` runs, and `DemoReleaseGateTest` runs each demo's choice with a stubbed `docker`
- `make release` creates the GitHub release itself (`make github-release`), with the JARs and `RELEASE_NOTES.md`'s
  section as its notes (`make github-release-notes` prints them), before it deploys the docs site, so the Quick Start's
  JAR downloads work as soon as the site shows the release
- `make site-version` reads `examples/` too, whose cloud-proxy compose file the Cloud Platforms page shows with an image
  tag, and `SiteVersionTest` checks that no other file a page includes names a version
- `bin/docker-agent.sh` and `bin/docker-proxy.sh` say when Docker Hub has no image of the version the docs give yet,
  rather than leave it to `docker run`'s pull error
- CodeScene no longer rates the Kotlin sources on Primitive Obsession, String Heavy Function Arguments, Excess Number of
  Function Arguments, or Global Conditionals, which flagged the code's intended shape and pushed changes into
  workarounds; its function-level rules (Complex Method, Bumpy Road Ahead, Complex Conditional, nesting, Large Method)
  still apply, and detekt still bounds parameter lists
- The tests take less than half as long: `make tests` reruns only the tests rather than every task, the harness
  profile defaults to MINI, as in CI (`make medium-tests` replaces `make mini-tests`), and specs that waited out fixed
  timeouts or sleeps, or built the Docker images while skipped, no longer do
- CI's build job is one Gradle invocation, and builds the Ktor demo in the `consumer-check` job instead
  (`make ktor-demo-check`, also in `make ci`)
- With BuildConfig the same for every build of a commit, main isn't recompiled on each Gradle invocation, and compiled
  classes and test results can come from the build cache; the harness profile is a test input, and a run of the
  container specs always runs
- A run of every spec splits them between two Test tasks that run at once, each in its own JVM: `harnessTest`, the
  harness specs, which share fixed ports, and `unitTest`, the rest; `test` runs both, and a run with `--tests` or
  `-x test` isn't split. `TestPortsTest` fails on a spec outside `harness/` that starts a proxy and agent the harness's
  way or binds a harness port, and the admin-path specs move to `harness/`
- The container specs take half as long: a run of only them runs three at a time, and with `RUN_CONTAINER_TESTS=true`
  the test task builds the fat JARs, so `make container-tests` and CI's job are one Gradle invocation. The scaling
  spec starts its containers in batches, and the failover spec's agent no longer waits out a 30s connect deadline
  re-probing the stopped proxy
- The Java compiles no longer wait for the Kotlin ones, since no Java source uses its own source set's Kotlin classes,
  and CI's build job runs `check` rather than `build`, leaving the fat JARs to the jobs that build and test them
- `TestPortsTest` fails on a port a spec binds that a demo publishes on the host (a compose port, a kind `hostPort`,
  or a `demo.sh` port default), since a spec run while that demo was up reached the demo's container. The admin-path
  specs and `HarnessHelpersTest` move off the basics and network demos' ports (8098, 8099, 9511)
- `HarnessHelpersTest`'s free-port spec and `AgentHttpServiceTest`'s refused-target specs use `TestPorts` ports of
  their own, where they took one from a closed `ServerSocket(0)`, in the ephemeral range, which another process could
  bind before the check; `awaitPortFree`'s failure carries the last bind's exception as its cause
- The XXLARGE harness profile (`make xxl-tests`) runs with a 16g heap for the harness specs' JVM (the other specs' keeps
  1g), 1,000 concurrent clients, and 100 parallel queries against 30 HTTP servers, and XLARGE with 500 concurrent
  clients
- `make docker-build` builds the proxy and agent images for this machine into the local Docker, as
  `prometheus-proxy:local` and `prometheus-agent:local`, and `make docker-scan` builds them and lists their CVEs with
  Docker Scout, the libraries inside the fat jars included
- `make codescene` runs CodeScene's pull request check locally with its `cs` CLI, on the branch's changes since
  `origin/master`, uncommitted ones included, and fails on the findings the check fails on
- The Homebrew formulae keep within Homebrew's 118-character lines, past which the tap's style check failed the 4.6.0
  formulae, and `HomebrewFormulaTest` checks them with the version and checksum filled in
- Dependabot holds the Spring Boot demo's Maven image at JDK 25: it reads the JDK in the image's tag as part of the
  version, so JDK 26 came as a patch update
- Tests now pin four agent promises that had none: every agent metric takes `launch_id` first and loses a stopped
  agent's series (`PER_LAUNCH`), an embedded agent leaves the JVM metric groups to its host, `fromEnvironment()`
  reads the process's environment, and a `MetricsSource` that throws a `VirtualMachineError` propagates it, while
  one stuck past its timeout holds neither another path's scrape nor the agent's shutdown
- `./gradlew test --tests=X`, the equals form, runs only the specs it names, as `--tests X` does, where it ran every
  spec, and with `RUN_CONTAINER_TESTS=true` the harness specs three at a time; and `./gradlew unitTest --tests X` runs
  one spec outside the harness
- The files the specs read are test inputs, so an edit to a workflow, the `Makefile`, `docs/TESTING.md`, a docs page,
  or a demo reruns the unit specs rather than passing on the last run's result, and an edit to a test config or
  certificate reruns every partition
- The docs guards see more: `TestingGuideTest` and `TestPortsTest` read the Ktor plugin's and the Spring Boot
  starter's tests; `ConfigFileKeysTest` checks the keys `setting()` calls give and every HOCON block in the docs, the
  snippets they include among them; the new `CliReferenceTest` checks the CLI Reference's options, variables, and
  anchors against the code, and the configuration pages' rows and every link to it against the CLI Reference;
  `WebsiteConfigKeysTest` checks the defaults of the settings left to gRPC against gRPC's own; the new
  `DemoTourTablesTest` checks each demo's What This Demo Shows table against its tour's parts, its README's Guided Tour
  headings, and the page sections `demo.sh` links to; and the new `DocsCodeBlocksTest` fails on a docs HOCON block
  that scrapes `localhost:8083` without turning the port on, and on a diagram description that breaks a word at its
  hyphen
- Update the GitHub Actions the workflows pin by commit SHA: `actions/setup-java` 6.2.0 → 6.3.0 and
  `anthropics/claude-code-action` 1.0.275 → 1.0.280 (#477, #521, #554)
- `ProxyRegistry.tla` drops an orphaned connection's unread path notices as the code does, where it let the dead
  connection deliver them, checks that no invalidated connection holds any (`InvalidatedHasNoNotices`), and sends a
  refused reclaim the notice the proxy sends it
- `ProxyPathManagerLincheckTest` runs takeovers and reclaims under contention, among agents of several launches: a
  reclaim never takes a path from a live agent of another launch, and the waiting lists and unread notices stay
  consistent

### Documentation

- The gRPC service definition says that a `PathNotice` with no path is a keepalive, which the agent ignores, sent to
  every agent that reads the notices stream, and AGENTS.md no longer says that every stream's keepalives wait for the
  other side to say at registration that it takes them
- The nginx example (`nginx/docker/nginx.conf`) raises `grpc_read_timeout` and `client_body_timeout`, and the README
  and the Advanced Topics, Troubleshooting, and Kubernetes pages say to: nginx closes a gRPC stream that's quiet for
  60 seconds, so with its defaults an agent reconnected every minute and was briefly without its paths, even while it
  was scraped, since its stream for chunked results is quiet while its results are small. The example drops
  `client_header_timeout`, which doesn't apply to a quiet stream
- The nginx example and the nginx demo's entrances set `client_max_body_size 0`, and the README and the Advanced
  Topics, Troubleshooting, and Kubernetes pages say to: nginx counts all an agent sends on a stream as one request
  body, so with its default limit, 1 MB, every agent is cut off with 413 each time its results add up to a megabyte.
  The nginx demo also names the path notices among the streams `grpc_read_timeout` covers, which its 504s come from,
  and its tour waits for the day-long timeouts and the shorter keepalive to take hold
- The Advanced Topics page says that an `nginx -s reload` leaves a connected agent on an old worker, under the old
  config, for as long as its connection lasts, which with keepalives is indefinitely, and that
  `worker_shutdown_timeout` bounds it; that an agent dialing a TLS-terminating nginx needs a trust collection; and the
  Dashboard page, that behind a reverse proxy the dashboard's WebSocket needs the `Upgrade` and `Connection` headers
  passed and the browser's `Host` header, or its address in `proxy.dashboard.allowedOrigins`
- The Embedded Agent page has a Debugging section: the agent's admin endpoints and `/debug`, turned on with
  `ADMIN_ENABLED` and `DEBUG_ENABLED` (or `setting()` in code), what each shows, its logs, the proxy's view, and its
  metrics on the Agents dashboard with `agentMetricsAt`. The Ktor demo turns them on from the
  coffee shop's environment, publishes the admin port on `127.0.0.1:8393`, and adds `./demo.sh debug` and a tour part
  that walks through them
- The pages that said the dashboard has no authentication say how to set its login, and that it needs TLS in front
- The docs site's diagrams open full size with a click, or Enter, and stay sharp at any size. They wait for the page's
  font before they're drawn, and their labels are measured at the size they're drawn at, so on a first visit, Safari's
  included, their labels no longer overflow their boxes
- The demo pages' screenshots are taken at three times the pixel density, and their lightbox no longer draws one
  larger than its pixels, so their text is sharp when opened on a large screen and when zoomed
- The docs site wears the dashboard's look: burnt orange for links, the current page, and focus, and its system
  monospace for the headings, the navigation's sections, and code, with the reading text in the system's sans, so no
  page loads a web font from Google. It follows the reader's light or dark setting, where it always opened dark
- The docs site's "Edit this page" and "View source" links open the page's source, where they led to a missing
  file; each heading has a permalink; the production checklist renders as checkboxes; and HOCON examples are
  highlighted. The site's Markdown extensions had replaced Zensical's defaults, which these come back with
- The docs site's reference tables break a flag, key, or variable only after a dot, an underscore, or a slash, where
  they broke one at any letter, and the CLI Reference gives its tables the table of contents' width. Its callouts and
  tables are a size larger, its index pages are titled by their headings, not "Overview", a missing page offers the
  way back, and Back from the KDocs returns to the page before them
- The docs site's sidebar has seven sections, in the order a reader goes: Get Started, Demos, Configure, Deploy,
  Operate, Embed, and Reference, where it had nine, one of a single page and one of eight. Each embedded demo sits
  beside the integration it shows, the monitoring pages beside the dashboards, and a new Demos page lists all seven
  demos, what each shows, and what it needs, where the home page listed them before its introduction
- The docs site no longer loads Context7's chat widget, added in 4.4.2: its button covered the screenshots' lightbox
  and the narrow-screen menu, and screen readers couldn't reach it. The README no longer mentions it
- A link to a docs site page, pasted into a chat or a social post, previews with the page's heading, the site's
  description, and a card of its own (OpenGraph and Twitter tags, `images/social-card.png`), where it showed a bare
  URL. The site's header stays in place as the page scrolls, so search and the color toggle are always at hand
- The Quick Start's install, proxy, and agent steps share their tabs (JAR, Homebrew, Docker, Helm), so a choice in
  one opens the same tab in the others, and its JAR tab gives the download commands, where it only linked to the
  releases. Its Verify step shows what the agent logs once it's connected, and what the proxy's 404 and 503 mean, and
  the TLS page shows how to confirm TLS is on, in the agent's log and with `openssl s_client`. The pages' literal
  ` -- ` are em dashes
- The docs site's screenshot lightbox is a dialog a keyboard and a screen reader can use: it hides the page behind
  it from a screen reader, names each screenshot by its caption, takes the focus when it opens, keeps Tab among its
  buttons, and gives the focus back to the screenshot when it closes, where the focus stayed on the page behind it.
  The pages' cards use the sidebar's icons, each the icon of the page it opens, where they used two other icon sets,
  and the Embedded Agent page's upgrade notes are a page of their own, Upgrading an Embedded Agent
- The docs site's diagrams are drawn top to bottom, outside the firewall above inside it, where drawn left to right
  they were scaled to a third or a half of their size to fit the page, and their labels to 5 to 9 pixels; they draw
  at full size now, and the Architecture page's sequence diagram at about 13. The reading text runs about 75
  characters a line, where it ran about 95, while code, tables, and screenshots keep the column's width. A code
  block's Copy and Select buttons show while the pointer is over it, on its own color, where the end of its first line
  showed through them, and the screenshots' lightbox is GLightbox 3.3.1 served from the site, where the theme fetched
  whichever 3.x was newest from unpkg
- The docs site's home page is the sidebar's first item, Home. It keeps its diagram, benefits, and use cases, and ends
  with three ways on: installing it, a demo, and onboarding a team. Its Quick Start tabs are gone, whose CLI tab ran a
  jar it never downloaded, and so are its six cards. Every heading on the site and in the READMEs is title case
- The docs site's CLI Reference groups its settings by what they configure (ports, admin and metrics, dashboard, TLS,
  gRPC, and the rest), in tables whose columns line up, stacks each setting's option over its environment variable,
  and gives each row an anchor named by its config key (`#agent.scrapeTimeoutSecs`), marked when a link lands on it.
  Each section of the Agent and Proxy configuration pages has a table of its settings, each key over its option and
  variable, linked to its row, with its default, and its config example fits the column, where comments ran off its
  edge. The pages that name `maxAgentInactivitySecs` link to it, and the site's tables take the dashboard's padding
- The docs site's, the README's, and `llms.txt`'s commands that fetch an example config or a Grafana dashboard fetch
  it at the release's tag, where they fetched `master`'s, which can be ahead of the images and JARs they run
- The Security page has the steps for onboarding a team: choose its path prefix and token, add its identity, restart
  the proxy (which reconnects every agent, now said up front rather than in a closing note), hand over the token, and
  confirm the team's agents on the dashboard. Its identity examples read each token from an environment variable,
  where they wrote it in the config, and the Running in Production page says that revoking an identity takes a restart
- The docs site's callouts take the dashboard's colors: amber for a warning and red for a danger, with a note, a tip,
  and an info neutral, where the theme gave each a hue of its own and a warning the orange that marks a link. Light
  mode's code sits on the dashboard's cool gray, and its links are a shade darker, so they keep 4.5:1 on every ground
- The docs site sets what a command prints apart from what you type: the Quick Start's Verify step and the demo pages
  show a log or a script's output outlined, under a label naming whose output it is, with no Copy button, and Verify
  shows the agent's log with the dashboard's ok light and its HTTP statuses as the dashboard's green and red pills
- The docs site's diagrams each have a text equivalent, which a screen reader reads with the diagram's button, named
  by the diagram's title, where it heard only "Enlarge the diagram". A diagram too tall to show whole at its size on
  the page opens at up to twice that size, to scroll through, where it opened smaller than on the page. The
  screenshots' lightbox marks the focused button in the site's orange, where GLightbox drew a navy ring the overlay all
  but hid, and Tab no longer stops on each line of a code block
- The docs site's headings step by a third, 32, 24, and 18px, and each section's heading has a hairline above it, so
  the levels tell apart in the monospace most browsers draw them in, which has no weight between regular and bold.
  The basics demo's scenarios have short titles, on its page, in its tour, and in its README, so its page's contents
  fit a line each, and their links still work. Callouts and screenshot captions take the tables' size
- The Embedded Agent page shows the builder first, and starting the agent from a config file after it, where the file
  came first. The production checklist links each item to the section that covers it, and draws checkboxes, where it
  drew circles, and the Quick Start says once which places its `proxy-host.example.com` stands for
- The docs site's lists with a code block in them, a procedure's steps or a demo's scenarios, give their code the
  column's width, where it was held to the reading measure and scrolled sideways. A card's link underlines only the
  page's name, and the screenshots' lightbox sets its caption on the dashboard's dark surface, where it was a white bar
- The basics demo's tour ends with a part on the dashboard's login: `./demo.sh login` restarts the proxy with a
  dashboard password in its environment (`DEMO_DASHBOARD_PASSWORD` in its compose file), and `login-off` without it.
  Its readiness checks take a login page's 401 as the proxy answering
- The Embedded Agent page lists each way to run an embedded agent, and each setting's name in every way of giving it,
  the builder, a config key, the starter and plugin, and an environment variable, with which one wins, and the
  settings that have no builder method. The Monitoring page compares an agent's metrics port with its proxy path, and
  says when the port is still worth turning on: for a scraper on the agent's own network, which can read an agent that
  can't reach the proxy
- The Embedded Agent page shows, in Kotlin and Java, the shutdown hook a program that runs until it's stopped adds,
  which ends its work on SIGTERM and waits up to 25 seconds for `main` to return, so `use` stops the agent after the
  work, and says not to call `exitProcess()` or `System.exit()` from `main` once it's added, which would hang the JVM
  until the hook gives up (`EmbeddedAgentShutdownKotlinExample`, `EmbeddedAgentShutdownJavaExample`). The plain Kotlin
  demo's ovens add the same hook
- The Spring Boot demo's `application.yml` says where the authority's default, `prometheus-proxy`, comes from and when
  to set `PROMETHEUS_PROXY_AUTHORITY`, and the Plain Kotlin Demo page's Java tab names `startIfConfigured`'s
  `logBanner` argument
- The demos' tours, scenarios, READMEs, and pages say what each demo shows, after a review that ran every demo: an
  evicted agent's paths, and a scaled-in oven's, stay on the Paths view as `gone` for an hour while `/discovery`
  drops them; freezing the basics demo's agent-east also stops the proxy's own metrics, which reach Prometheus
  through it; the Kubernetes demo's series counts, timings, port-forward, and prerequisites, the Ktor demo's alert
  timings, and the network demo's Zipkin link and alerts match what happens; the Spring Boot demo's `versions` marks
  each library older, the same, or newer, and its graph counts the batches roasted in the last minute
- The demos' scenarios no longer print a false result or wait in silence when there's nothing to do: the Ktor
  demo's `rollback` and `deploy`, the Kubernetes demo's `add-service` run twice, the network demo's `proxy-down
  proxy-standby`, and the nginx demo's timeout and keepalive scenarios run out of the tour's order. The nginx demo's
  `reset` and `keepalive` reconnect each agent once, not twice, and its Troubleshooting covers the 400, 499, and
  502 codes in nginx's log and gRPC's harmless `Stream closed before write` warning
- The demos remember a moved port: `make up` saves each `*_PORT` variable it's given in the demo's `docker/.env`,
  which every later command and docker compose read, so a port is set once; the Kubernetes demo reads its ports back
  from the running clusters. Every tour keeps a long URL whole, on a line of its own, and ends with the other six
  demos in the Demos page's order, which every demo page and README now lists too, and `make up` no longer ends with
  docker compose's Killing and Restarting lines
- The network demo's tour puts the demo back as `make up` starts it before a part, and its scenarios say when the
  demo isn't running; the nginx demo's config scenarios wait for nginx's reload and print their headline first. Every
  demo page's scenario table has a How it works column, the Ktor and plain Kotlin demos' images are named
  `ktor-app` and `plain-kotlin-app`, and the demos' messages end each URL's sentence with it
- Add the November 23, 2026 code review (`docs/archive/CODE_REVIEW_NOVEMBER_23_2026.md`, archived once all 72 of its
  findings were resolved): 72 findings (8 medium, 64 low, none high), each with a status, and a 17-step fix plan in
  waves of steps that can run in parallel. The November 11 review moves to `docs/archive/`, since all 43 of its
  findings are resolved, and `docs/security-agent-authentication.md` links it there
- Each demo's README and page has a What This Demo Shows table, a row for each part of its tour, with what it shows
  and why, linked from `make up` and `make tour`. The demos point to their READMEs and to their pages on the docs site,
  which describe the latest release, so a demo run from `master` between releases still names a guide that matches
  it, and the pages drop their What You Need sections, which the Demos page says once
- Every numbered step of the demos' tours shows something. The Spring Boot demo's part 4 shows Actuator reporting the
  agent UNKNOWN and the roastery UP while the proxy is away
- Each demo's table of URLs names the variable that moves each port
- Corrections from the November 23 review: `agent.metrics.proxyPath` in the README, `llms.txt`, and the metrics guides,
  whose port self-scrape turns the port on; a target's own 404, and the 408, in the Quick Start's Verify step; the
  security doc's account of a displaced agent; the Embedded Agent page's `logLevel` default and what a refused
  `PROMETHEUS_*` value shows; the agent dashboard's Helm commands without a namespace; the proxy's zipped-size limit
  in Troubleshooting, Production, and the proxy's configuration page; `-D` precedence in `llms.txt`; and the check
  order of agent auth's path globs
- The maintainer docs describe what 4.7.0 ships: the API summaries, the dashboards' design and product docs, the
  `make` targets in `docs/TESTING.md`, and the release skill's version files, the last two now checked by specs
- The API reference shows the module's and each package's description from `docs/packages.md`, which it had never
  included, and names its module `Prometheus Proxy` rather than `root project 'prometheus-proxy'`

### Dependencies

- Update common-utils 5.2.0 → 5.3.0, which embedders get transitively
- Update Netty 4.2.20.Final → 4.2.21.Final, which embedders get through the published POM (#522)
- Update the images' `gcr.io/distroless/base-nossl-debian13` base to its latest digest, `3a2dbf1` → `f21fdfe` (#504)
- Update the docs site's Zensical 0.1.1 → 0.1.2, with platformdirs 4.14.5 → 4.14.7, in `website/uv.lock`

## [4.6.0] - 2026-11-20

### New Features

- `Agent.startAsyncAgent(config)` starts an embedded agent from a Typesafe `Config` built in memory, so a host's token,
  the proxy's certificate, and scrape credentials needn't sit in a config file. It is always embedded: a setting it
  can't use throws `ConfigLoadException`. `typesafe-config` is now an `api` dependency, on a host's compile classpath
- `EmbeddedAgentInfo.isConnected` and `proxyEndpoint` report, live, whether the embedded agent is connected to a proxy
  with its paths registered, and to which, for a host's health check. The Spring Boot demo's roastery reports them in
  Actuator's `/actuator/health`, as UNKNOWN rather than DOWN when the agent isn't connected
- `EmbeddedAgentConfig` builds an embedded agent's settings with a typed method for each, `embeddedAgent { }` from
  Kotlin and `EmbeddedAgentConfig.builder()` from Java, in place of a hand-built `Config`. `scrapeSelf` points the
  agent at its host's own `/metrics`, percent-encoding Basic Auth credentials into the URL
- The proxy and the agent take each TLS certificate, key, and trust collection as PEM text, or its base64, in place of
  a file: `tls.certChainPem`, `tls.privateKeyPem`, and `tls.trustCertCollectionPem`, or the `CERT_CHAIN_PEM`,
  `PRIVATE_KEY_PEM`, and `TRUST_CERT_COLLECTION_PEM` environment variables. The Docker images, which have no shell to
  write a variable to a file, run TLS on a platform that passes secrets as environment variables. A file and a PEM for
  the same piece are refused, and a PEM is never logged
- A fourth demo, `demos/embedded`: a Ktor coffee shop with the agent embedded, started from an in-memory config, the
  stock proxy taking its TLS certificate and key from PEM variables, and Prometheus and Grafana beside it. Its tour
  covers a rush, an alert, a deploy that hands the agent's paths to the new version, the proxy going away, and secrets
  from the environment. `make up` builds the app inside Docker against the latest release; CI builds it against the
  checkout
- A fifth demo, `demos/spring-boot`: a Spring Boot roastery in Java, built with Maven, with the agent embedded through
  `EmbeddedAgentConfig.builder()` in a `SmartLifecycle` bean, reading Actuator's metrics behind Spring Security. Its
  tour covers the agent's lifecycle with the app's, the versions of the agent's libraries Spring Boot picks, and a
  graceful shutdown. `make spring-boot-demo-check` builds it against the checkout and runs the agent at Spring Boot's
  versions

### Bug Fixes

- Each demo's `make up` checks for the tools it needs before it pulls, builds, or starts anything, and names a missing one: Docker, running, with Compose v2 (the basics and network demos) or kind, `kubectl`, and Helm (the Kubernetes demo), and `curl`, without which the wait for each service retried for two minutes and then blamed the service. `make up-local` also checks for a JDK 17 or later, the one `JAVA_HOME` names or else the one on the PATH

### Build & Tooling

- The proxy and agent fat JARs declare `Enable-Native-Access: ALL-UNNAMED` in their manifest, so `java -jar` on Java
  24 and later runs them without Java's restricted-method warning and with no flag. The Docker images and the Homebrew
  scripts no longer pass `--enable-native-access`
- The weekly Actions Cleanup workflow runs daily, since the security scan saves a new ~1 GB Trivy database each day it runs and a week of them reached GitHub's 10 GB cache limit, whose eviction reached master's Gradle caches. It deletes the runs past the repository's 30-day log retention (`LOG_RETENTION_DAYS`), not 90 days, so a run isn't listed after its logs are gone, and it lists every run: filtered by `status=completed`, GitHub returned only the newest 1,000, so the old runs it was meant to delete never reached it
- `make release` tags the release commit and pushes the tag (the new `make release-tag`) before it deploys the docs site, whose `git clone --branch` commands check the tag out, so the site never names a tag that doesn't exist yet; the tag used to come only with the GitHub release, after the deploy. The GitHub release step creates the release on the pushed tag (`gh release create --verify-tag`)
- The root `Makefile`'s `make demos-up`, `demos-up-local`, and `demos-down` start or stop every demo in turn, and keep
  going past one that fails
- IntelliJ imports the embedded demo's coffee shop, `demos/embedded/app`, as a second linked Gradle project, on the
  root's Gradle wrapper (its wrapper properties are a symlink to the root's), so its sources resolve in the IDE
- The KDocs build gives Dokka the runtime classpath, so publishing no longer warns that it can't resolve common-utils'
  `DropwizardExports`

### Documentation

- The README, the website's home page, and the basics and network demos' READMEs, pages, and tours say the Kubernetes demo needs kind, `kubectl`, and Helm as well as Docker where they point to it, and its own README and page say so up front
- The clone commands for the demos and the Helm charts check out the latest release's tag (`--branch 4.5.0`, quietly, with `-c advice.detachedHead=false`), so the demo's scripts are the ones released with the images it pulls, rather than whatever `master` holds, and are never ahead of a release whose images aren't published yet. The release bump updates the tag in each (`RELEASE_VERSION_FILES` lists the files), and `make release-check` fails on one still on the previous release's
- The website's Basics Demo page moved from `demo/` to `basics-demo/`, matching the other two demo pages; the old address redirects to it, `#` anchors included. The three demo pages have icons in the site's navigation
- The website's configuration precedence ranks environment variables above `-D` properties, as the options resolve
  them: a setting's environment variable overrides its `-D` value, which overrides the config file. It had the two the
  other way round
- The README's table-of-contents links to Architecture, Building from Source, and Advanced Features work on GitHub,
  whose heading anchors kept those emoji's invisible variation selector. The Basics and Kubernetes demo pages no longer
  say the images are built from the clone, the Running in Production page's health-probe advice renders as a list
  item instead of text inside the HA section, and the KDocs page's fallback link points into the site
- Where the docs offer consolidated mode for redundancy (Running in Production, Troubleshooting, the Glossary,
  Architecture, Agent Configuration, and the README), they say each agent should scrape its own instance of the
  service, since agents that scrape the same endpoint send each series twice. Running in Production no longer offers
  it for rolling upgrades, which a redeploy with the same identity handles
- The Glossary, the home page, and the README describe failback as the agent does it: a failed connect or a rejected
  registration moves it to the next endpoint, and only a registered connection that drops sends it back to the head
  of the list, so it returns to a recovered primary at its next reconnect
- The Security page's Current limits note no longer says identity tokens can't come from environment variables,
  which the same page shows HOCON substitution doing
- Troubleshooting's Registration is rejected table lists the identity, takeover, path-limit, and reserved-path
  rejections, and says which ones the agent retries
- A Cloud Platforms page runs an embedded agent in an app on ECS on Fargate, Cloud Run, Azure Container Apps, or
  another platform, with the proxy on AWS, GCP, Azure, DigitalOcean, or Railway, and `examples/cloud-proxy` holds a
  proxy and Prometheus to start from. TLS Setup, Docker, Embedded Agent, and the CLI Reference cover the PEM settings
  and the in-memory config. An Embedded Demo page walks through the new demo with screenshots
- TLS Setup shows how to create a private CA and the proxy's and agents' certificates with OpenSSL or LibreSSL, in
  place of a link to gRPC's example
- The demos' dashboard links to Prometheus, and the Dashboard page's link examples, open Prometheus 3's query page,
  `/query`, rather than `/graph`, which only redirects to it
- `docs/cli-args.md`, a second hand-kept copy of the website's CLI Reference, now points to it, as does the README
- The README's architecture diagram has a dark-mode version (`docs/prometheus-proxy-dark.png`), served to dark themes,
  since its arrows and labels, black on a transparent background, vanished on GitHub's dark theme. It and the light
  version (`docs/prometheus-proxy-light.png`) sit on opaque cards in their theme's page color, so either still reads
  when the browser's preferred color scheme differs from the page's theme. `make readme-diagram` regenerates both from
  `docs/prometheus-proxy.png` (`scripts/readme_diagram.py`) after the diagram changes
- The README's New Features section summarizes the latest release and links the release notes and changelog for the
  earlier ones; each release now replaces the summary (`docs/RELEASE.md` step 2) rather than adding to it. Its
  Examples & Use Cases section is folded into the others: the example configs into Configuration Examples, the common
  scenarios into Architecture, federation and Nginx into Advanced Features, and gRPC reflection into Security & TLS
- README fixes: the admin endpoints include `/threaddump`, the TLS Docker agent no longer publishes ports its config
  doesn't enable and dials `mymachine.local` like the other examples, and Troubleshooting names the HTTP client cache
  flags
- The Embedded Agent page documents `EmbeddedAgentInfo.shutdown()` and `Agent.startSyncAgent()`, the Basics Demo
  page's scenarios follow the tour's order, and the Dashboard page has a navigation icon
- Copy fixes: Service Discovery explains the Blitz verification path; TLS Setup's Override Authority speaks of
  subject alternative names; Troubleshooting drops the entry for a fat-JAR bug fixed in 3.2.0, says disabled admin and
  metrics ports refuse connections rather than answer 404, and quotes the proxy's log line for an identity's denied
  path; and Agent Configuration gathers its path rules under one heading

### Dependencies

- Update Gradle 9.9.1 → 9.9.2
- Update Logback 1.6.7 → 1.6.8
- Update the dashboard's htmx 4.0.1 → 4.0.2
- Update the documentation site's Python dependency lock (`website/uv.lock`): pymdown-extensions 13.0 → 13.1 and
  backrefs 8.2 → 8.3
- Update the basics, network, and Kubernetes demos' simulated services' image, `python:3.14-alpine` →
  `python:3.15-alpine` (#455, #456, #457)
- Update the GitHub Actions the workflows pin by commit SHA: `anthropics/claude-code-action` 1.0.271 → 1.0.275 (#458)

## [4.5.0] - 2026-11-17

### Behavior Changes

- **The library jar no longer carries a `logback.xml`.** It moves to `src/shadow/resources/`, so only the fat JARs and the Docker images include it, and they log as before. Logback, and Spring Boot ahead of `logback-spring.xml`, used it as an embedding application's logging config, replacing the host's own. An embedder that relied on it now gets Logback's default, DEBUG to the console, until it adds its own
- **An embedded agent reports every setting it rejects as a `ConfigLoadException`.** With `exitOnMissingConfig = false`, a wrong-typed or out-of-range value, an unresolved substitution, a duplicate `pathConfigs` or `filters` entry, a bad filter regex, or a trust store or TLS file that can't be loaded escaped `startAsyncAgent` and `startSyncAgent` as an `IllegalArgumentException` or a Typesafe `ConfigException`. Both now throw `ConfigLoadException`, with the original as its cause. A failure to start is still an `IllegalStateException`, and building an `Agent` directly still throws `IllegalArgumentException`
- **The new `proxy.internal.maxTargetUrlLength` (default 2048) cuts a path's target URL**, after its credentials are redacted, and the path's source is cut to `maxAgentFieldLength` (256). The proxy only shows them, on the dashboard and `/debug`; the agent scrapes its own copy of the URL. `0` turns the limit off, and a negative value fails startup
- **A path with whitespace, a control character, `?`, or `#` is refused** at registration as `INVALID_PATH`, which the agent doesn't retry, and the agent refuses such a `pathConfigs` entry at startup. No scrape could reach such a path. Every other character is still accepted
- **The new `proxy.internal.maxAgentsPerIdentity` (default 10000) limits the agents connected as one identity with the transport filter disabled.** A connect past the limit is refused with `RESOURCE_EXHAUSTED`, which the agent retries as a failed connect. With agent auth off, or on the legacy `agentToken`, every agent shares one identity, so the limit is a total. `0` turns it off, and a negative value fails startup. With the transport filter on, the default, nothing changes
- **`proxy.http.idleTimeoutSecs` must be `-1` or positive.** With `0`, or another negative value, the scrape port closed every connection without answering, so every scrape failed while the proxy looked healthy; such a value now fails startup
- **A service discovery `targetPrefix` of `host:port` with a query or fragment fails startup**, as one given as a URL already did; Prometheus built broken scrape URLs from it
- **A `proxy.auth` identity named `legacy-agent-token` fails startup**, whether or not `proxy.agentToken` is set. It's the name the legacy shared token resolves to, which the dashboard shows as *shared token*, so a real identity of that name passed for it
- **Two non-consolidated agents with the same path no longer take it from each other without end.** The later registration still takes the path, but the agent it displaces now stays connected without it, unless it's a stale connection of the same launch, and the proxy logs which agent took it. Disconnected, the displaced agent reconnected within seconds and took the path back, failing the scrapes in flight at each switch
- **A dashboard tab gives up its WebSocket while it is hidden** and reconnects when it's shown (htmx 4's `pauseOnBackground`), so a background tab no longer holds one of `proxy.dashboard.maxSessions`' sessions or receives pushes
- **`proxy.dashboard.recentScrapesQueueSize` is gone.** Each agent's recent scrapes come from the per-path histories (see New Features); a config that still sets it starts, the key ignored

### Security

- Dashboard pages render the most recent snapshot instead of collecting a new one per request, so requesting pages in a loop can no longer slow scrapes. Pages, sessions, and the push loop share at most one collect per `proxy.dashboard.refreshIntervalSecs`, and a snapshot is never reused across an agent or path coming or going
- Maven builds that embed the agent get the patched Jackson and netty-tcnative natives. Maven ignores a dependency's BOM imports and keys a dependency by its classifier, so those builds resolved Jackson 2.12.7, and netty-tcnative 2.0.84.Final natives under 2.0.85.Final classes. The POM now pins Jackson 2.23.0, through a new `jackson` bundle, and declares the five native jars at the catalog's version
- A chunked transfer ends with its scrape. An agent that sent a scrape's header and chunks but no summary kept up to `maxZippedContentSizeMBytes` per scrape on the proxy for as long as its stream stayed open. The scrape's handler now removes its transfer as it returns, one stream may have at most twice `proxy.internal.scrapeRequestBacklogUnhealthySize` transfers under way, and a header's text fields are cut to 4,096 characters
- A registered path's target URL and source are bounded (see Behavior Changes); kept whole, about 100 registrations could exhaust the Helm chart's proxy heap. A scrape's failure reason, URL, and content type are cut to 4,096 characters before `/debug` keeps them or the log shows them. A URL is redacted before it's cut, so a cut can't leave part of a password
- Service discovery parses each path's labels once, at registration, rather than on every request to the unauthenticated scrape port, each of which logged every bad value at WARN, up to about 160 MiB of logs a request
- Agent-supplied values are escaped in the proxy's logs. Paths, label keys, and an agent's name, host name, and launch ID reached the logs with line breaks intact, so an agent could forge log lines. `AgentValues.shownValue` cuts each one and escapes its control characters (`\n`, `\r`, `\t`, `\uXXXX`)
- The scrape port logs an unknown path, and with DEBUG on each request's path and query, cut and escaped, so its clients can't write terminal escapes or very long text into the log
- A config URL's credentials are redacted from the exception and the log when a config that loaded holds a rejected setting, through the whole cause chain, not only the top exception
- With the transport filter disabled, `readRequestsFromProxy` looks the agent context up once, and streams and removes only that context. AgentIds are sequential, so an agent of one identity could name the next ID and, once an agent of another identity connected under it, read its scrape requests, with any forwarded `Authorization` header, or disconnect it. A request for an agentId no agent has is refused. `ProxyRegistry.tla` models the stream
- With the transport filter disabled, one caller can no longer add agents without limit, each with its own path quota, by connecting in a loop (see `maxAgentsPerIdentity` in Behavior Changes)

### New Features

- A demo of the dashboard and Grafana, in `demos/basics`: a proxy with its dashboard and service discovery, three agents (one of them a consolidated pair), simulated services, Prometheus with the project's alerting rules, and Grafana with the project's dashboards. Its scenarios show a failing and a hung target, an agent stopped or frozen until it's evicted, services discovered at runtime, per-team identities with a contractor's agent refused a path, and one agent's config deployed twice. Each demo has its own Makefile (`help`, `up`, `up-local`, `down`, `status`, `open`, `tour`, `logs`, and `screenshots`), so the root `Makefile` has no demo targets
- A network demo, in `demos/network`: a proxy and its standby, two agents, and a simulated WAN between them (Toxiproxy 2.13.0, one link per agent per proxy), with Prometheus, Grafana, and Zipkin. `./demo.sh` adds latency (`far`), throttles a link (`thin`), cuts one silently (`cut`), makes one flaky (`flaky`), takes the WAN or a proxy down, and filters at the agent (`filter`); `heal` undoes everything. Its ports are 100 above the basics demo's, so both can run at once
- A Kubernetes demo, in `demos/kubernetes`: the project's Helm charts on two kind clusters, the proxy and Prometheus in one, and the agent and three services in the other, which exposes nothing. A small `targets-sync` script writes each annotated Service into the agent's discovery file, so annotating a Service is all it takes for Prometheus to scrape it. Its scenarios add and remove a service, delete the agent's pod, and change the agent's config, timing each. It needs kind 0.33.0 or later and Helm 3 or 4, and its ports are 200 above the basics demo's
- Each demo's `make up` runs the latest release's proxy and agent images from Docker Hub, at the version the docs give (`make site-version`), so it needs no JDK; `make up-local` runs the proxy and agent built from the checkout. Until a release after the demo's `NEEDS_RELEASE_AFTER` is out, `make up` builds from the checkout too. Each demo's README and website page lists what it needs, and every demo runs with `gmake` where GNU make has that name and there's no `make`
- Each demo's `make tour` walks through its scenarios one numbered step at a time, giving each part's length and saying what to open, click, and watch, and how the step causes what you see (`PART=n` starts from part n)
- The dashboard keeps each path's recent scrapes in a history of its own, and the Paths view shows it in a new History column, as a row of dots and the share that succeeded. Each path keeps `proxy.dashboard.pathHistorySize` scrapes (default 20); until it has that many, faint dots hold their places. A path whose agent has gone stays for `proxy.dashboard.departedPathRetentionSecs` (default 3600) after it was last seen, with its identity and target, even if it was never scraped; at most 1,000 gone paths are kept. Each agent's Recent scrapes, its latest 25, come from these histories
- The dashboard shows auth identities: with agent authentication on, the Paths view has an Identity column, and each agent's row and detail panel name the identity it connected as. The legacy shared `agentToken` reads *shared token*
- The Paths view has a search box, matching a path, agent, target URL, or identity, and a **Problems only** filter, for paths that are failing or gone. Both go into the URL (`/dashboard/paths?q=…&problems=1`). The status bar counts the failing paths, and the tab's title the problem paths
- An Activity view, at `/dashboard/activity`: agents connected, disconnected, evicted, or refused; paths registered, removed, taken over, or rejected, with the reason; and calls with a missing or unknown agent token. Refusals reached only the log before, and they are the usual reason a team's metrics never appear. It keeps the last `proxy.dashboard.activityLogSize` events (default 500) in memory, folds a burst of like events into one counted line, and has the search and **Problems only**
- A Scrape button on each live path scrapes it at once, through its agent, as Prometheus would, and shows the status, timing, size, content type, metric families and samples, and the first 2 KB of the body. It isn't counted as one of Prometheus's scrapes by the proxy or in the path's History, and the Activity view records who asked. The scrape request's new `dashboard_scrape` field tells the agent, which counts it in the new `agent_dashboard_scrapes_total` instead of its `agent_scrape_*` metrics; an older agent ignores the field, and an older proxy leaves it false. At most four run at once, and a path at most once every five seconds. The route, `POST /dashboard/scrape`, is behind the page guard, which now also requires the `HX-Request` header on anything but a GET. `proxy.dashboard.scrapeNowEnabled = false` removes it
- `proxy.dashboard.links` adds a Links column to the Paths view: each entry is a name and a URL template filled in from the path (`{path}`, `{agent}`, `{identity}`, and `{label.<name>}`), each value percent-encoded, and a row missing a value gets no link rather than a broken one. An entry's optional `icon`, `prometheus` or `grafana`, shows the tool's brand icon in place of its name, from the Simple Icons WebJar (16.2.0), whose two SVGs the build copies in, so the proxy serves them itself. A link the dashboard can't use, including one with a placeholder in its scheme or host, fails startup, naming it
- A **Column guide** button on the Paths and Activity views opens a short explanation of each of the table's columns, which stays open as the table updates. The header and the guide are built from one list of columns, so no column lacks an explanation
- The Paths view has buttons that copy a path's URL on the proxy, built from the address the dashboard was opened at, and its target URL, on a plain-http page too
- The dashboard shows scrape times in the browser's time zone, as Grafana does; a time's tooltip gives its date and zone
- The Agents view highlights the row under the pointer in an agent's Registered paths and Recent scrapes

### Bug Fixes

- The proxy no longer evicts an agent on a link too slow for Prometheus's scrape timeout. Results and chunks that arrived late didn't count as activity, and an agent that is always sending sends no heartbeats, so it was evicted every `maxAgentInactivitySecs` and reconnected at once. Every message an agent sends now marks it active; with the transport filter disabled, only when the call presents the agent's identity
- An agent that connects while the proxy is starting keeps its connection; its stream had ended at once, so it reconnected every `reconnectPauseSecs` until startup finished
- Zipkin tracing can be turned on: with `agent.internal.zipkin.enabled` or `proxy.internal.zipkin.enabled` set, the agent and the proxy threw `UninitializedPropertyAccessException` at startup. Their spans are named for their `serviceName` settings (`prometheus-agent` and `prometheus-proxy` by default) rather than `grpc_client` and `grpc_server`
- Java embedders can compile against the published artifact. `service-utils`, whose `GenericService` both `Agent` and `Proxy` extend, is now a compile-scope (`api`) dependency, and `Agent.startAsyncAgent` has `@JvmOverloads`, so Java can leave out `logBanner`
- The published Gradle module no longer has an empty `shadowRuntimeElements` variant
- A standalone agent or proxy given a setting it rejects logs one line, `Invalid configuration: …`, and exits 1, instead of ending with an uncaught exception's stack trace
- `PROXY_HOSTNAME` overrides a malformed or blank `agent.proxy.endpoints` or `agent.proxy.hostname`; the agent had failed at startup on the config value it was told to ignore
- A scrape of a path with more than one leading slash, such as `//orders_metrics`, is served as `/orders_metrics` is; the agent answered 404, and the scrape was left out of the proxy's latency and size metrics. An agent also drops the leading slash an older proxy sends. A blitz path configured with a leading slash is answered and can't be registered, and one that names no reachable path fails startup
- The agent no longer logs a WARN with a stack trace on every attempt when gRPC words a repeated failure differently, as a `DEADLINE_EXCEEDED` does with its timings: connect failures, discovered-path registrations, and discovery polls compare failures by gRPC status (`Utils.failureKey`). A static path's failed retry, and a stale discovered path's failed unregister, log a WARN once, then DEBUG, and a static path's failed retry backs off as a rejection does, up to `agent.internal.rejectedPathRetryMaxSecs`
- A result, chunk, or summary that arrives after Prometheus's timeout is logged at DEBUG, where each logged a WARN; the `client_cancelled` and `timed_out` outcomes still count the scrape
- A connection that never authenticated, once evicted, logs its close at DEBUG rather than INFO
- `proxy_chunked_transfers_abandoned_total` counts the transfers reclaimed when an agent disconnects or is evicted; it stayed near zero
- An agent on an in-process channel no longer keeps every message it sends in gRPC's retry buffer: in-process channels are built without retry
- The dashboard's scripts are served at URLs that carry the htmx version (`/dashboard/assets/4.0.1/…`), so a browser can't keep a cached htmx through an upgrade; the old URLs return 404
- The dashboard: a table scrolled sideways keeps its place across refreshes; selecting an agent no longer flips back to the previous one when a refresh crosses the click; the agent list keeps keyboard focus; the detail pane doesn't flash "Select an agent" as the WebSocket connects; a lost connection is announced to screen readers once per outage; and a consolidated path shows the target URL of the agent its row names, including after the first agent to register it leaves

### Documentation

- The website has Basics, Network, and Kubernetes Demo pages, with screenshots in the reader's light or dark theme; a screenshot opens full size in a lightbox, and the arrows step through the page's others. The home page points to them
- The Docker quick starts connect. The agent ran with `examples/simple.conf`'s `localhost`, its own container, so it never reached the proxy; they now share a Docker network, give the agent `PROXY_HOSTNAME`, and turn on the proxy's metrics, and `simple.conf` reads the proxy's metrics from `PROXY_HOSTNAME` when it's set. The README's production Docker commands no longer combine `--rm` with `--restart`, which Docker refuses, and give the metrics' URLs on port 8080
- The example configs quote their numeric label values, which since 4.4.0 drew warnings and were left out of service discovery
- The website's Embedded Agent page has Logging and Upgrading from 4.4.x sections, the latter covering the logging, exception, Jackson, and protobuf changes, and it, the Security page, and the KDoc say which settings throw `ConfigLoadException` and that the cause chain is redacted
- The website's Troubleshooting page explains the `Invalid configuration:` line a rejected setting ends with, and lists the settings that fail startup since 4.5.0
- The website documents `maxTargetUrlLength`, `maxAgentsPerIdentity`, and `idleTimeoutSecs`, the path characters that are refused, and the service discovery targets that fail startup. The notes on the transport filter said a disconnected agent lingers until `maxAgentInactivitySecs`; one that disconnects is removed at once
- The agent chart's README and `values.yaml` warn against more than one replica, which gives Prometheus every series once per replica, and the Advanced Topics page's Consolidated Mode section warns that two consolidated agents scraping one endpoint do the same; the Kubernetes page says to keep the agent at one replica
- The metrics guide gives the agent's scrape latency buckets as 5ms to 90s, and it and the website say `launch_id` identifies each agent instance, not each process. The Production page no longer offers `EmbeddedAgentInfo.close()`, which doesn't exist. KDoc and help text no longer list `all` as a log level, and describe the service discovery target as it has worked since 4.4.0
- The website's Running in Production page says how long a proxy switch takes, and its Zipkin section what is traced and why Zipkin should start first
- The website's menu has one Operations section, with the Dashboard page in it
- Add the November 2026 code review (`docs/archive/CODE_REVIEW_NOVEMBER_11_2026.md`, archived once all 43 of its findings were resolved); the October 2026 review, all of whose findings are resolved, moves to `docs/archive/`

### Build & Tooling

- The docs site deploys only with a release. A push to `master` builds the site and the KDocs as a check, without deploying them, and `make release` deploys with `make gh-docs`, a `workflow_dispatch`. The new `make site-version` prints the version the site gives, which `bin/docker-*.sh` now run. `SiteVersionTest` and `CiHygieneTest` pin both
- A new `consumer-check` CI job, `make consumer-check`, builds a Maven project that depends only on the artifact about to be published and compiles the website's embedded-agent examples, failing unless Maven resolves Jackson, netty-tcnative, Netty, and protobuf at the catalog's versions and finds no `logback.xml`. Run on 4.4.2's build, it failed on Jackson, netty-tcnative, the `logback.xml`, and the Java example. `make release-check` requires it
- New checks of the configs and docs against the code. `ConfigFileKeysTest` fails on a setting `config/config.conf` doesn't declare, in a shipped, demo, or test config or a `-D` setting a test passes, and loads each config; `DocsExamplesTest` loads every example config and rejects a `docker run` with both `--rm` and `--restart`; and `LocalTestConfigTest` keeps the tests from fetching configs from GitHub. They found the harness's misnamed Zipkin and chunk-size keys, which did nothing, so the chunking specs had run at 32 KB; they now chunk at 1 KB, and a new harness test checks a scrape several chunks long
- Each code-review fix has tests that fail on the code before it, among them the new `ChunkedTransferLifetimeLincheckTest`, `InProcessZipkinTest`, and `AgentGrpcStreamRetentionTest`, and two tests that could pass without checking what they claim now check it. `ProxyRegistry.tla` covers the request stream and the displaced agent; `make tla-checks` takes about 25 seconds
- CI installs a pinned uv, 0.13.7, and the container suite pins its nginx and Prometheus images by digest
- `make publish-maven-central` and `make publish-snapshot` read the Maven Central credentials from the macOS keychain and pass them only to the publishing command; they, and `make release-check`, fail early when either entry is missing
- `make check-rules` validates the demos' Prometheus configs and rules, `CiHygieneTest` requires their images to be pinned by digest, and Dependabot watches them. Each demo's `make screenshots` retakes its website page's screenshots
- `.codacy.yml` leaves the tests out of Codacy's duplication metric
- Comments and help text the distroless move left stale, and `PathDiscoveryService`'s KDoc, match the code

### Dependencies

- Update kotlinx-serialization 1.12.0 → 1.13.0, which reverts 1.12.0's wrapping of serializer exceptions in `JsonException`; the proxy and agent catch every JSON parse failure, so their behavior doesn't change
- Update Logback 1.6.6 → 1.6.7, whose `<propertiesConfigurator>` scanning fixes the shipped logging configs don't use
- Update the dashboard's htmx 2.0.11 → 4.0.1, a rewrite that ships its own WebSocket extension, so the `htmx-ext-ws` WebJar is dropped. The pushed frames and messages are unchanged, so a page opened before the upgrade keeps working until it's reloaded
- Update protobuf 3.25.9 → 4.36.2, ahead of the 3.25.9 grpc-java 1.85.1 depends on; grpc's generated classes run on the 4.x runtime. The POM pins protobuf-java and protobuf-java-util, through a new `protobuf` bundle, since code protoc 4.x generates needs a 4.x runtime
- Update netty-tcnative 2.0.85.Final → 2.0.86.Final, BoringSSL hardening with no published advisory: it wipes session ticket keys before freeing them, rejects a malformed ALPN protocol list, and refuses session timeouts and certificate-list limits that BoringSSL would have silently changed
- Update Kotest 6.2.6 → 6.2.7; tests only
- Update the documentation site's Python dependency lock (`website/uv.lock`): Zensical 0.0.74 → 0.1.1, its beta, which drops its `deepmerge` dependency, with zensical-ui 0.0.41 → 0.0.42; pymdown-extensions 12.3 → 13.0, a major release, after which the site's tabs, snippets, admonitions, emoji, and code highlighting render as before; mkdocs-material 9.8.0 → 9.8.1 (#398); backrefs 8.1 → 8.2, click 8.5.0 → 8.5.1, Markdown 3.11.2 → 3.11.3, platformdirs 4.14.3 → 4.14.5, and watchdog 7.0.0 → 7.1.0
- Update the images' `gcr.io/distroless/base-nossl-debian13` base to its latest digest, `d710a5c` → `3a2dbf1` (#394)
- Update the GitHub Actions the workflows pin by commit SHA: `actions/setup-java` 6.1.0 → 6.2.0, `github/codeql-action` 4.39.2 → 4.39.3, `azure/setup-helm` 5.0.1 → 5.1.0, and `anthropics/claude-code-action` 1.0.267 → 1.0.271 (#396, #437, #441)

### Internal

- Why an agent was removed is a `RemovalReason` enum rather than a string, and the refused-connect WARN's once-a-minute throttle is a shared, bounded `KeyedThrottle`, which the dashboard's scrape-now cooldown uses too
- The scrape machinery moves out of `ProxyHttpRoutes` into the new `ScrapeDispatch`, whose submit functions take one `ScrapeSpec`; `ProxyHttpRoutes` keeps the routes and what they record
- The dashboard's script moves to `DashboardScript`, and the Paths view's table to `PathTableHtml`

## [4.4.2] - 2026-11-10

### Security

- The proxy and agent images move from the Ubuntu 24.04 of their `eclipse-temurin:25-jre-noble` base to Google's distroless Debian 13 (`gcr.io/distroless/base-nossl-debian13`), which has glibc, CA certificates, and time zone data but no shell or package manager; a build stage copies in the same Temurin JRE 25.0.5. That drops `apt`, whose CVE-2026-109518 failed the required `image-scan` check on the Ubuntu base while no rebuilt Temurin image carried Ubuntu's fix, and takes the images from 108 OS packages to 7, so fewer OS vulnerabilities reach them, and distroless is rebuilt from Debian's updates rather than waiting on a Temurin build. The images add the `prometheus` user (UID and GID 1001, home `/app`) and the C.UTF-8 locale distroless lacks, so they run as before, and are about 150 MB smaller. Without a shell, `docker exec … sh` and `kubectl exec` no longer work in them (`kubectl debug` attaches a container that has one), and an image built `FROM` them can't `RUN` commands

- Raise Netty 4.2.19.Final → 4.2.20.Final, a security release whose notes list 10 advisories. Those in modules the fat JARs and images ship are three out-of-bounds reads in `netty-buffer`, unbounded memory use in `netty-codec-http2`, control characters not neutralized in `netty-codec-http`, and a mutual-TLS authentication bypass through session resumption in `netty-handler`; the others are in modules they don't (`netty-resolver-dns`, `netty-codec-http3`, `netty-codec-mqtt`, and the QUIC codecs). It is the release the override raises every Netty module grpc-netty brings to, except netty-tcnative, and the `netty` bundle pins it in the published POM for builds that embed the agent. netty-tcnative moves to 2.0.85.Final, the version 4.2.20.Final is built against (see Dependencies)

### Build & Tooling

- `ContainersPackagingTest` reads `/app`'s owner from the archive `docker cp` gets rather than running `stat` in the image, which has no shell, and checks that each image's JVM knows its user and uses UTF-8, which the distroless base's missing passwd entry and locales would break
- `make publish-snapshot` and `make publish-local-snapshot` publish the `gradle.properties` version as it is when it already ends in `-SNAPSHOT`, as `4.4.2-SNAPSHOT` does; they appended a second suffix and published `4.4.2-SNAPSHOT-SNAPSHOT`. A release version still gets `-SNAPSHOT` appended

### Documentation

- Add Context7's chat widget to every page of the documentation site, for questions about the API answered from Context7's index of this repository (`/pambrose/prometheus-proxy`). A theme override (`website/prometheus-proxy/overrides/main.html`, set as the theme's `custom_dir`) loads it; the README links to the library's Context7 page instead, since GitHub drops scripts from a rendered README

### Dependencies

- Update Typesafe Config 1.4.9 → 1.4.10, whose HOCON parser rejects text after a list or an object in a value, where earlier versions dropped it: `a = [1] suffix`, which loaded as `[1]`, and `a = [0, 1] | [2, 3]`, which loaded as `[0, 1, 2, 3]`, now fail with `ConfigException.WrongType`, as does a substitution after a list or an object that resolves to a string, so a proxy or agent config file with such a value no longer loads. Whitespace between lists or objects still concatenates or merges them. A value that starts with `-.`, such as `-.33`, is read as a string in a `.conf` file (`getDouble` still reads it as -0.33) and rejected in a JSON one. It also keeps an integer just past the `Long` range a number, where it had clamped it to `Long.MAX_VALUE` or read it as a string, and `ConfigObject.values()` no longer drops entries whose values are equal
- Update kotlin-logging 8.0.4 → 8.0.7: 8.0.5 and 8.0.6 fix the caller `logger.at(...)` reports and keep `withLoggingContextAsync` entries off the thread's MDC, and the proxy and agent call neither; 8.0.7 only updates its own dependencies
- Update Jackson 2.22.4 → 2.23.0, the version Dropwizard's `metrics-json` is raised to; a maintenance release with no listed behavior changes
- Update netty-tcnative (`netty-tcnative-boringssl-static`) 2.0.84.Final → 2.0.85.Final, the BoringSSL bindings Netty uses for TLS on the platforms the fat JARs carry natives for (Linux and macOS on x86_64 and aarch64, and Windows on x86_64), and the version Netty 4.2.20.Final is built against. It fixes an out-of-bounds read in ALPN protocol selection when no protocol matches, native memory leaks in certificate and private-key setup, and allocation failures that went unchecked; sends `unknown_ca` when the trust manager rejects a truncated chain; and stops sign-extending int options into the 64-bit SSL options. No advisory is published for it. Its macOS natives need macOS 11 or later; on an older macOS, Netty falls back to the JDK's TLS
- Update build tooling: Gradle wrapper 9.8.2 → 9.9.1, the protobuf Gradle plugin 0.10.0 → 0.10.1, the `com.pambrose` Gradle plugins (`envvar`, `kotlinter`, and `testing`) 1.1.8 → 1.1.9, MockK 1.14.11 → 1.14.12, and Dokka 2.2.0 → 2.3.0, which updates the FreeMarker, jsoup, and Jackson it bundles past known vulnerabilities. Dokka runs only to generate the API docs, which change only cosmetically: `EnvVars` is shown as an `enum class`, with its `entries`, `values`, and `valueOf` under companion headings, and the methods `Agent` and `Proxy` inherit from Guava's `Service` no longer mark their parameter types nullable
- Update the documentation site's Python dependency lock (`website/uv.lock`): Zensical 0.0.72 → 0.0.74, which adds the `zensical-ui` package as a dependency, plus platformdirs 4.13.5 → 4.14.3, python-dateutil 3.0.0 → 4.0.0, which drops its `six` dependency, tzdata 2026.5 → 2026.6, and watchdog 6.0.0 → 7.0.0
- Update the GitHub Actions the workflows pin by commit SHA: `gradle/actions/setup-gradle` 6.4.0 → 6.4.1, `astral-sh/setup-uv` 10.3.2 → 10.3.3, and `anthropics/claude-code-action` 1.0.262 → 1.0.266 (#367); then `anthropics/claude-code-action` → 1.0.267, `helm/kind-action` 1.15.1 → 1.15.2, `github/codeql-action` 4.39.1 → 4.39.2, and `zizmorcore/zizmor-action` 0.8.0 → 0.8.1, with zizmor itself still at 1.31.1 (#371). setup-gradle 6.4.1 fixes GHSA-chpw-2mqm-95cc in its `dependency-submission` action, which the workflows don't use

## [4.4.1] - 2026-11-01

### Security

- The proxy and agent images take the current build of their digest-pinned `eclipse-temurin:25-jre-noble` base, which moves the JRE 25.0.4.1 → 25.0.5, the October 2026 Java security update. Its trust store no longer holds the eMudhra roots `emSign Root CA - C1`, `emSign ECC Root CA - C3`, and `emSign ECC Root CA - G3`, which Temurin's October releases removed after the eMudhra CA compromise, so a connection that relies on the JRE's default trust store, such as an agent scraping an HTTPS target with `agent.http.trustStorePath` unset, no longer accepts a certificate issued under them; `emSign Root CA - G1`, which Mozilla still trusts, stays. The required `image-scan` check couldn't flag the old JRE: Trivy scans the image's Ubuntu packages, and Temurin installs the JRE outside them. The Ubuntu packages are unchanged

### Build & Tooling

- The Docker images carry the release version in `org.opencontainers.image.version`, and the commit they were built from and the repository in `org.opencontainers.image.revision` and `org.opencontainers.image.source`, set by `make docker-push` (`IMAGE_LABELS` in the `Makefile`). They had only the version label their Ubuntu base sets, `24.04`, which tools that read image labels showed as the image's version

### Dependencies

- Update the Gradle versions plugin (`io.github.ben-manes.versions`, which `make versions` runs) 0.66.0 → 0.67.0
- Update the documentation site's Python dependency lock (`website/uv.lock`): deepmerge 3.0.1 → 4.0.0, which Zensical uses to merge its config; the generated site is unchanged
- Update the GitHub Actions the workflows pin by commit SHA: `anthropics/claude-code-action` 1.0.259 → 1.0.262 and `zizmorcore/zizmor-action` 0.7.1 → 0.8.0, which only adds support for zizmor prereleases; zizmor itself stays at 1.31.1 (#363). The Claude Code workflow now checks out the pull request commit it fetched as the run started, where it took the branch's tip, and skips the run if the branch moved after the `@claude` comment, so a push made after the comment can't change the code the run reads; mention `@claude` again to run on the new commit
- Update `mkdocs-material` 9.7.7 → 9.8.0 (`website/pyproject.toml` and `website/uv.lock`), a security release that raises its minimum Jinja2, Markdown, Pygments, and PyMdown Extensions versions past ones with known advisories; the lock already held newer versions of all four (#362). The site needs it only for the emoji icons `zensical.toml` configures (`material.extensions.emoji`), and Material for MkDocs reaches end of life on May 5, 2027

## [4.4.0] - 2026-10-29

### Security

- Builds that embed the agent now get the patched Netty. Since 4.2.0, the override that raises the Netty grpc-netty brings (4.2.17.Final with grpc 1.85.1, which has CVE-2026-93492; 4.2.16.Final in 4.3.0, which has the critical CVE-2026-75595) to 4.2.18.Final was a `resolutionStrategy` rule, which changes only this build's own resolution: it reached the fat JARs and Docker images, but the only Netty entry in the published POM was `netty-tcnative-boringssl-static`, so a host depending on `com.pambrose:prometheus-proxy` resolved the vulnerable Netty. The Netty modules grpc-netty brings are now declared as runtime dependencies at 4.2.19.Final (the `netty` bundle in `libs.versions.toml`), so the POM and the Gradle module pin them, and a Netty module on the runtime classpath that the bundle doesn't list fails the build
- Raise Netty 4.2.18.Final → 4.2.19.Final, a security release fixing 16 advisories, among them request smuggling and CRLF injection in `netty-codec-http`, unbounded resource use in `netty-codec-http2`, `netty-codec-http`, and `netty-codec-base`, and an SNI routing bypass in `netty-handler`. It is the release the override raises every Netty module grpc-netty brings to, except netty-tcnative, and the one the published POM pins for embedders (#339)
- Finish 4.1.0's binding of a scrape result to the agent the scrape was sent to. The ownership check looked the `scrapeId` up on its own and let one it didn't find through, and `ScrapeRequestManager.assignScrapeResults` then looked it up again, so if the HTTP handler started tracking that `scrapeId` for another agent's scrape between the two lookups, the result completed that scrape. Scrape IDs come from one sequential, process-wide counter, so an authenticated agent can learn it from its own scrapes and aim at the next few. `assignScrapeResults` and `failScrapeRequest` now take the connection's owner check and apply it to the wrapper they complete or fail, so the check and the act read one lookup, and a result for an untracked `scrapeId` is dropped. A chunked `HEADER` looks its scrape up once, checks that wrapper's owner, and records that agent as the transfer's owner, which its `CHUNK` and `SUMMARY` messages are checked against; a second `HEADER` for a transfer under way no longer replaces it (`AgentContextManager.putChunkedContext` uses `putIfAbsent`). With `transportFilterDisabled`, the identity check reads the bound identity of the agent the tracked scrape names, where before it looked that agent up in `AgentContextManager` and let the result through once the agent was gone. `ProxyRegistry.tla` gains a `SameLookup` constant that restores the old split check, for which TLC reports `AnswerFromOwner` violated, and `ScrapeResultOwnershipLincheckTest` races tracking a scrape against another agent's answer for it
- An authenticated agent can no longer stall the proxy with a path its identity's globs don't match. `registerPath` matched the path against the caller's `proxy.auth` globs before checking its length, which only `addPath` did, so a path of up to about 4M characters (gRPC's 4 MiB message limit) reached the match, and `AgentAuthManager.globToRegex` turned each `*` into `.*`, whose backtracking tries every placement of every star: `*_*_*_*_metrics` took about 9 seconds on a 512-character path it didn't match, and `*_*_*_metrics` 34 seconds on 4,000 characters, each call holding a gRPC executor thread. The length, blank, `/`, multi-segment, and labels-size checks are now `ProxyPathManager.formRejection`, which `registerPath` runs before authorizing the path and `addPath` still runs too, so an over-long path is refused as `INVALID_PATH` before any glob sees it, and a blank one is refused as `INVALID_PATH` instead of failing the call with `UNKNOWN`. Globs are matched by `AgentAuthManager.globMatches`, a two-pointer matcher that backs up only to the last `*`, so its work is at most the path's length times the glob's (`AgentIdentity` now holds the glob strings). Its `*` also matches line terminators, which the regex's `.` didn't. The denial's WARN and reason, and the multi-segment and blank-path reasons, show at most the first 64 characters of the path (`ProxyPathManager.shownPath`), where the denial logged the path whole on every call
- The proxy bounds what an agent reports about itself at `registerAgent`. `AgentContext.assignProperties` stored the agent name, host name, launch ID, and proxy endpoint list unchecked, bounded only by gRPC's 4 MiB message limit, and each is repeated for every path the agent serves, up to `maxPathsPerAgent` (20,000): in the per-path INFO lines, service discovery's `agentName` and `hostName` labels, the dashboard, and `/debug`. The new `proxy.internal.maxAgentFieldLength` (default 256) cuts the name, host name, launch ID, and each endpoint to that many characters, never inside a surrogate pair, and `maxAgentProxyEndpoints` (default 16) cuts the endpoint list to that many entries; `0` turns either off, and a negative value fails startup. The fields are cut rather than rejected, so the agent stays registered, and the proxy logs one WARN naming the fields it cut and their sizes, not their values. The INFO lines logged for each path an agent registers, takes over, or loses (`Added path`, `Overwriting path`, `Invalidating orphaned`, `Removed path`) name the `agentId` instead of printing the agent context or, on removal, the path's whole entry with its labels. The agent port keeps gRPC's default 4 MiB `maxInboundMessageSize`, since an agent may set `chunkContentSizeKbs` up to 4,032 KB and the proxy can't tell which it chose
- A connection that never calls `connectAgent` is announced as a connected agent. The transport filter adds each connection's context pending, and only `connectAgent` announced it, so a client that skipped that call, learning its `agentId` from the `agent-id` header of any response, could register paths and serve scrapes while missing from the dashboard's agent list, `proxy_agent_map_size`, the backlog health check, and the `AgentConnected` and `AgentDisconnected` events. `ProxyServerInterceptor` now announces the connection on every call that reaches it, which is only a call `AgentAuthServerInterceptor`, a server-wide interceptor that runs first, has accepted; `connectAgent` no longer announces itself. The stock agent calls `connectAgent` first, so nothing changes for it, and no client is rejected
- The proxy and agent images take the current build of their digest-pinned `eclipse-temurin:25-jre-noble` base, whose `libbrotli1` 1.1.0-2ubuntu0.1 fixes CVE-2026-111497 (HIGH), an out-of-bounds write in the Brotli decoder; the base 4.3.0 pinned has 1.1.0-2build2, which failed the required `image-scan` check. The JDK is unchanged at 25.0.4.1

### New Features

- The Helm charts can take their config from a Secret. A config with `proxy.auth` tokens, or an agent's with credentials in its target URLs, could be given only as `config` or `existingConfigMap`, so it sat in plaintext in a ConfigMap, which more people can often read than Secrets. Each chart's new `existingSecret` names a Secret with a `proxy.conf` or `agent.conf` key, mounted where the ConfigMap would be, and the chart then renders no ConfigMap of its own. The proxy chart's `values.yaml` and README show the other way, substituting each token from an environment variable set from a Secret (`token = ${TEAM_A_TOKEN}`), which the Security page now documents too; its example had shown `auth { identities: [ … ] }`, which isn't the schema (`auth = [ { name, token, paths } ]`) and failed at startup. A `secret-config-values.yaml` in each chart's `ci/` is rendered by `make helm-lint`, which fails if it renders a ConfigMap or doesn't mount the Secret
- The agent sends the target the scrape timeout it enforces, in `X-Prometheus-Scrape-Timeout-Seconds`: the shorter of `agent.scrapeTimeoutSecs` and the timeout Prometheus sent, in Prometheus's format (`10`, `2.5`), as Prometheus does when it scrapes a target directly. Exporters that size their work by it, such as blackbox_exporter and snmp_exporter, fell back to their own budget, so the agent's timeout cut off a probe of a dead host and the scrape failed instead of reporting `probe_success 0`

### Bug Fixes

- Service discovery gives Prometheus targets it accepts. Each target was `sdTargetPrefix` as given, and the default and every documented value were URLs (`http://localhost:8080/`), but Prometheus takes a target as `__address__`, which can't contain `/`: it dropped every discovered target. `sdTargetPrefix` is now parsed at startup as `host:port`, or as an `http` or `https` URL that is split into the target (its host and port), a `__scheme__` label, and a prefix for `__metrics_path__`; anything else fails startup when service discovery is enabled. The default is `localhost:8080`, and the docs and examples give `host:port`. A new container spec (`ContainersServiceDiscoveryTest`) has Prometheus scrape through `http_sd_configs`; against the old code it found no target
- Service discovery leaves out agent labels Prometheus can't decode: a value that isn't a string, or a name outside `[a-zA-Z_][a-zA-Z0-9_]*`. Prometheus decodes the labels as a map of string to string, and one entry that isn't fails the whole response, so a single agent's labels stopped every target behind the proxy from updating, and after a Prometheus restart left it with none. The proxy warns naming them when the path registers, and the agent warns at startup for a `pathConfigs` entry. The path still registers, since labels matter only to service discovery
- The proxy refuses to register a path it serves itself: `favicon.ico`, and the service discovery and blitz paths when those are enabled. Registered, such a path was advertised in service discovery but could never be scraped: the discovery path returned the discovery JSON, `favicon.ico` a 404, and the blitz path `42`
- A metric filter matches a metric name that the target writes quoted, as Prometheus 3's `escaping=allow-utf-8`, which the agent passes on, lets a name outside the legacy character set be written: `# TYPE "a.b" counter`, and `{"a.b",job="x"} 1` with the name first in the braces. `MetricFilter` kept the quotes in the family name and read such a sample's name as `""`, so an allow list dropped the allowed family and a deny list couldn't drop it. The name is now unquoted and unescaped (`\\`, `\"`, `\n`) before it is matched, a quoted histogram's suffixed samples still belong to its family, and a line with blanks before its first token, which the text format allows, is judged by its name
- Discovered paths survive a reconnect while the discovery file is unreadable. The last-known-good set was the live path map, which every connect clears, so after a reconnect (a proxy restart, a network blip, a failover) the first reconcile failed again and no discovered path registered: every discovered target returned 404 until the file was fixed, while the WARN said the agent was keeping its current paths. `PathDiscoveryService` keeps the last list it read successfully and reconciles it when a read fails, which changes nothing while those paths are registered and registers them again after a reconnect
- A `pathConfigs` or discovered entry whose path is just `/` is skipped as unusable, like a blank one. It passed the check, normalized to `""`, and the `require` that rejects a blank path threw out of `registerPaths`, so the paths after it never registered and every connect failed. Two `pathConfigs` entries for one normalized path (`metrics` and `/metrics`) now fail the agent's startup, naming the path, the way two `agent.filters` entries already did: both registered, and the second's URL silently replaced the first's, here and on the proxy
- The agent loads `agent.http.trustStorePath` as it starts, and a trust store it can't load (a missing file, a wrong password) fails startup with an error naming the setting. It was loaded on the first scrape, so the agent connected and registered, then failed every scrape, HTTP targets included, re-reading the file each time, with an error that named the target rather than the agent's config
- `agent_scrape_request_count_total` counts every scrape the proxy asks for. It counted only the scrapes whose target answered: a path the agent doesn't serve returned before the count, so the documented `invalid_path` type was never emitted, and a fetch that failed left the type empty, which isn't counted, so with a target down the agents dashboard's Unsuccessful Scrapes by Agent panel stayed empty and the scrape rate fell. The count now happens in `fetchScrapeUrl`, and a fetch with no answer is counted as `timed_out` when it hit the agent's scrape timeout, or `failure` otherwise (a refused connection, a DNS failure). Both metrics pages list the new types
- `agent_scrape_request_latency_seconds` has the proxy latency histogram's buckets, adding 15, 30, 60, and 90 seconds: it stopped at 10, below the agent's own 15s scrape timeout, so every agent-side timeout and slow scrape landed in `+Inf`. Both histograms take the list from `MetricBuilders.SCRAPE_LATENCY_BUCKETS`
- With metrics on, a second agent in one JVM, or one started again after `shutdown()`, connects. Each agent registered its own collectors in the default registry, which in the 1.x client rejects a second collector with the same name and label names, so the second agent's first connect failed with an `IllegalArgumentException` and it reconnected every `reconnectPauseSecs`, forever, without registering a path; a second proxy would have failed the same way. The agents in a JVM now share one set of collectors (`SharedCollectors`), registered when the first one starts, registered again if the registry was cleared, and unregistered when the last one stops. The sampled gauges, `agent_scrape_backlog_size` and `agent_client_cache_size`, report one series per running agent, and a stopped agent's series, which all carry its `launch_id`, are removed. The proxies in a JVM share theirs the same way; their counters carry no `launch_id`, so they add up across the proxies, as do their sampled gauges. Both build their metrics at startup, so a registry that rejects them, for a host metric with one of their names, fails `startAsyncAgent()` instead of every connect
- An embedded agent's `logLevel` sets the level of the `io.prometheus` loggers instead of the root logger's, so `agent.logLevel = "warn"` no longer silences the host application's own INFO logs. A standalone agent and the proxy still set the root logger
- A stopped `Proxy` can be garbage collected. `ProxyGrpcService` added a JVM shutdown hook for its gRPC server and never removed it, and the hook held the server, and through it the whole `Proxy`, until the JVM exited. The proxy's own shutdown hook, added at startup and removed at shutdown, already stopped the server, so two hooks raced to stop it at exit
- `agent.http.maxContentLengthMBytes` now bounds the agent's memory. The agent fetched each target with a non-streaming request, which in Ktor reads the whole body into the heap before the response block runs, so both size checks measured a body that was already buffered. A target that kept sending (a misrouted URL, a log-tail endpoint) was buffered until the scrape timeout, and the `OutOfMemoryError` this can cause stops the agent, and an embedded agent's host JVM with it; a response whose `Content-Length` was over the limit was downloaded in full before its 413. The request now streams: an oversized `Content-Length` is rejected from the headers, and the call is cancelled so a target that stalls after them doesn't hold the scrape, and a body without one is read only to one byte past the limit. The June 2026 fix that capped the read never bounded memory for this reason
- Credentials in a target URL (`http://user:pass@host/metrics`) are sent as Basic auth with the first request. They were sent only in answer to a 401 challenge, so a target that answers an unauthenticated request with 403, or with a redirect to a login page, never received them, and every other protected scrape took two round trips. An `Authorization` header forwarded from Prometheus's scrape config is still sent instead, and the URL's credentials still answer a 401 to it
- The agent's two warnings for an oversized scrape (`Content length … exceeds maximum allowed size …` from the `Content-Length` header and `Content size exceeds …` from the body read) name the target URL, sanitized as in the agent's other logs, and the request's `scrapeId`, so an agent serving several paths shows which one failed. The failure reason returned to the proxy when `debugEnabled` is set is unchanged. The proxy's two `Missing ScrapeRequestWrapper` warnings in `ScrapeRequestManager` write `scrapeId:` instead of `scrape_id:`, as its other scrape logs do
- Fix the end-of-stream sweep of unfinished chunked transfers being skipped when an agent disconnects mid-transfer. grpc-kotlin cancels `writeChunkedResponsesToProxy` then, and the sweep, which fails each unfinished transfer's scrape as `agent_disconnected` and frees its buffer, ran after `runCatchingCancellable`, which rethrows `CancellationException`. That left only `Proxy.removeAgentContext`'s reclaim, which matched each transfer on the `headerAgentId` its header claimed, so a header naming another agent, or a transfer opened while the reclaim ran, kept a buffer of up to `maxZippedContentSizeMBytes` for good, and enough of them make `chunking_map_check` report unhealthy. The sweep now runs in a `finally`, and a transfer's owner is the agent its scrape was sent to, taken from the tracked request when the header arrives
- The proxy's readiness no longer flaps under ordinary load. The proxy chart's readiness probe, and the website's Kubernetes manifest, pointed at `/healthcheck`, whose `scrape_response_map_check` and `chunking_map_check` turned unhealthy at 25 entries (`scrapeRequestMapUnhealthySize` and `chunkContextMapUnhealthySize`), a fortieth of `maxInFlightScrapeRequests` (1000): about 500 targets scraped every 30s at 1.5s latency reach it. `agent_scrape_request_backlog` did so when one agent had 25 requests queued. Kubernetes then took the pod out of the Service, and since each agent stays connected to one pod, the scrapes for its agents' targets failed until the pod turned ready again, and the cycle repeated. The chart's readiness probe is now `/ping`, and the website describes the proxy's `/healthcheck` as a load signal to alert on. The two map thresholds default to `0`, which `ProxyOptions` resolves to 80% of `maxInFlightScrapeRequests` for the health checks and the dashboard's health bar; a configured value is kept, and one below 0 or above `maxInFlightScrapeRequests`, which the scrape map can't exceed, fails startup. `scrapeRequestBacklogUnhealthySize` is unchanged, since each agent's queue is capped at twice it
- Connections that never authenticate no longer log at INFO or count as evictions, finishing 4.1.0's quieting of pending contexts. Every HTTP/2 connection that never made an authenticated call, such as a client with a bad token, a port scanner, or a `grpc_health_probe` against the agent port, wrote `Removed …` at INFO from `AgentContextManager.removeFromContextManager` when it closed, and one that idled past `maxAgentInactivitySecs` wrote `Evicting …` at INFO too and counted in `proxy_eviction_count_total`, which the `ProxyFrequentEvictions` alert fires on. Both lines are at DEBUG for a context that was never announced, and only an announced one counts as an eviction
- The proxy cuts the agent-supplied values it logs before they're validated. An unknown or mismatched `agentId`, which is caller-supplied and bounded only by gRPC's 4 MiB message limit, was written whole in the connection-mismatch WARN, the `missing AgentContext` ERROR lines of `registerAgent`, `registerPath`, `unregisterPath`, and `sendHeartBeat`, their reasons, and `readRequestsFromProxy`'s `NOT_FOUND` description, and `ProxyPathManager.removePath` wrote `unregisterPath`'s path whole at ERROR. Each shows at most its first 64 characters, as path rejections do. `AgentContext`'s memo of the rejections it has logged keeps at most 1,000 paths per connection; past that a new rejection is logged at DEBUG
- A proxy outage no longer fills the agent's log with stack traces. `AgentGrpcService.connectAgent` logged every failed connect at ERROR with a stack trace, about 20 a minute with the 3s reconnect pause, and a dead primary in a failover list added one every time the agent fell back to it. It now logs a failure at WARN, with the stack trace, the first time and when it changes, and at DEBUG while it repeats, for each endpoint until a connect to it succeeds; its `Connecting to proxy` line drops to DEBUG while the endpoint keeps failing. A stream task that ends `UNAVAILABLE`, the proxy going away, is logged at WARN without a stack trace (`Utils.logStreamFailure`), where each disconnect wrote one to three ERROR stack traces
- An agent whose gRPC shutdown fails still stops its servers. `Agent.shutDown()` ran its steps in turn, so when `AgentGrpcService.shutDown()` threw, the HTTP client cache stayed open and `super.shutDown()` never stopped the admin and metrics servers or the Zipkin reporter, which kept their ports for the life of the JVM. Each step now runs whether or not an earlier one failed, and the first failure is rethrown with the others attached as suppressed exceptions, as common-utils' own `shutDown()` does

### Documentation

- Every embedded-agent example (the README, the website's Java and Kotlin snippets, and the `Agent` KDoc) passes `exitOnMissingConfig = false`. With `true` the agent isn't in embedded mode, so a config file that can't be parsed, an unreachable config URL, an invalid option, or `-v`/`-u` exited the host JVM, which `ConfigLoadException` exists to prevent. The website's parameter table and the `startSyncAgent` and `startAsyncAgent` KDoc describe both values, and the KDoc's `Agent(AgentOptions(args))` example, which didn't compile, passes `exitOnMissingConfig = true`. The embedded-agent page describes the shared metrics and the embedded log level
- The README's Kotlin badge reads `versions.kotlin` from `gradle/libs.versions.toml` on `master` (a shields.io dynamic TOML badge), so it follows each Kotlin update; the hard-coded badge had fallen behind the catalog twice. The Docker stats images link to the proxy's and agent's Docker Hub pages
- The security policy and the website's Security page say the scrape port (default `8080`, listening on `0.0.0.0`) has no authentication, and what that exposes: anyone who can reach it can have the agents scrape their targets, with the request's own query string and `Authorization` header passed through to the target, and, with service discovery on, list every path with its agents' names and hosts. With an exporter that takes its target as a query parameter, such as blackbox_exporter's `/probe?target=…`, that reaches any host the exporter can. The new Scrape Port Access section, and a line in Running in Production's checklist, recommend binding `proxy.http.host` to a private address, firewalling the port so only Prometheus reaches it, and care with such exporters; `SECURITY.md` lists the open scrape port as by design
- Fix wrong names on the website. Running in Production's tuning table gave `agent.maxConcurrentClients`, which doesn't exist, so an operator who set it got no error and scrapes stayed serialized at 1; the key is `agent.http.maxConcurrentClients`, which Troubleshooting now names too. The same table gave the default of `proxy.internal.maxUnzippedContentSizeMBytes` as "—"; it is 10. Troubleshooting named a `proxy_connected_agents` gauge, which doesn't exist; it is `proxy_agent_map_size`. Two pages gave `proxy.hostname` for the agent's `agent.proxy.hostname`. `llms.txt` said the HTTP server is Ktor's Netty engine; the scrape and dashboard servers use CIO, and the admin and metrics endpoints are Jetty. `DashboardMetricNamesTest` now checks the `proxy_*` and `agent_*` series the website's prose names against the exposed ones, and the new `WebsiteConfigKeysTest` checks the `proxy.` and `agent.` keys it names against `config/config.conf`, with the defaults its tables give
- `docs/TESTING.md` names the specs and helpers it had missed: `DashboardMetricNamesTest`, `LogbackConfigTest`, `MetricBuildersTest`, `SharedCollectorsTest`, the `MetricsMocks`, `DaemonAwait`, `Lincheck`, `KeyStoreTestSupport`, `DiscoveryTestSupport`, and `DashboardFixtures` helpers, and the website's snippet sources. It said `make all-tests` runs `tests` and `container-tests` and that `lincheck-tests` is left out of every other target; `all-tests` runs `lincheck-tests` too. The new `TestingGuideTest` fails when a spec isn't named in its package's section or a support file isn't named at all
- The scrape outcome docs no longer list `no_agents`, which the proxy never reported: a path whose agents have all gone is answered `invalid_agent_context` (404) first, and the path map never holds an empty agent list. The branch that would have reported it is gone, and Troubleshooting lists the case under 404
- The `Agent` KDoc no longer promises exponential reconnect backoff (connects are paced at one per `agent.internal.reconnectPauseSecs`), and `startSyncAgent`'s no longer says it blocks until shutdown: it returns once the agent is running

### Build & Tooling

- The weekly cache cleanup workflow (`.github/workflows/cache-cleanup.yml`), renamed `Actions Cleanup`, also deletes the workflow runs older than the repository's 90-day log retention, which stayed listed with no logs, and the skipped runs (a Claude Code comment trigger that didn't mention `@claude` never runs a job). It lists only completed runs, so a run in progress is never deleted, and reads the whole list before deleting anything. A one-off pass with the same script deleted 498 of the repository's 663 runs
- `make versions` lists only the dependencies that are behind (`group:name current -> latest`), any it could not check, and a newer Gradle when there is one, in place of the versions plugin's full report, which listed every up-to-date dependency first: 137 lines for five updates. `build.gradle.kts` gives `dependencyUpdates` an `outputFormatter` for this, since every built-in format prints the full report to the console; `rejectVersionIf` still applies. The new `make versions-all` prints the full report (`--output-formatter=plain`)
- Rename `CLAUDE.md` to `AGENTS.md`, the agent-neutral name most coding agents read
- `make ci` runs the CI workflow's jobs (`.github/workflows/ci.yml`) locally on the working tree, quickest first: `tla-checks`, `check-rules`, `helm-lint`, and the new `ci-build`, which runs the build job's two Gradle steps with `HARNESS_CONFIG=MINI`. A failed job doesn't stop the rest, as in CI, and the failed ones are listed at the end. The Codecov upload and the pull request's other workflows (container tests, image scan, zizmor, CodeQL) are not included
- `make release-check` requires a release date in both changelogs: a `## [VERSION] - YYYY-MM-DD` heading in `CHANGELOG.md`, and `_Released YYYY-MM-DD_` as the first line under `## VERSION` in `RELEASE_NOTES.md`. It matched only the heading, so a release could publish with both logs still saying it was unreleased
- `make release-check` requires the CI jobs a release depends on, not just a list of passing checks: each job in the `Makefile`'s new `RELEASE_REQUIRED_JOBS` (CI's `build`, `tla`, `rules`, and `helm`, the container tests and Helm smoke test, both image scans, CodeQL, and the zizmor scan) must have run for the commit and passed. Jobs are named by workflow file, since `ci.yml` and `docs.yml` both have a `build` job. Before, any non-empty list of passing checks was enough, so with `[skip ci]` or a disabled workflow a third-party check such as Codacy could be the whole list
- `make release-check` fails when a bumped file still has the previous release's version (the `CHANGELOG.md` section below the new one) where step 2 of `docs/RELEASE.md` bumps it: an image tag, the Maven coordinate or `<version>`, a chart's `version` or `appVersion`, or the backticked examples. A file passed if the new version appeared anywhere in it, so a chart with the new `version` and the old `appVersion` passed and deployed the old image by default. `RELEASE_VERSION_FILES` now also lists `docs/RELEASE.md` and the release skill, which step 2 bumps
- `make versions` no longer offers grpc-kotlin `1.5.0 -> 6f774052d1d6923f8af2e0023886d69949b695ee`: `rejectVersionIf` drops a candidate that is a full commit hash, which grpc-kotlin published to Maven Central as a version and the plugin ranked above every release
- Update zizmor 1.30.1 → 1.31.1 (`ZIZMOR_IMAGE` in the `Makefile` and both jobs of the `zizmor` workflow). Its `dangerous-triggers` audit now flags `issue_comment`, which the Claude Code workflow (`.github/workflows/claude.yml`) uses: the trigger stays, with an inline `zizmor: ignore`, and the job now starts only when the comment, review, or issue that mentions `@claude` was written by the repository owner, an organization member, or a collaborator (its `author_association`). Before, anyone's mention started a job, which claude-code-action's write-access check then stopped
- CI builds the docs site on every pull request: the new `docs-site` job in `ci.yml` runs `make build-site` (`uv run --locked zensical build --clean`), which `docs.yml` now runs too before it adds the KDocs. The site was first built on a push to `master`, so a moved snippet source (`zensical.toml` sets `check_paths = true`) or a Zensical update in Dependabot's weekly `docs-site` PR merged with every check green and broke the deploy. The job isn't named `build`, the name of a check the branch protection requires, so it can't stand in for CI's build job. `make ci` runs it, and `RELEASE_REQUIRED_JOBS` requires it, since a release now ends by deploying the site
- A push to `master` deploys the docs site only once the `gradle.properties` version is published: `docs.yml`'s build job looks for the version's POM on Maven Central and both its images on Docker Hub, and while one is missing it skips the deploy job with a notice (or a warning, when a registry doesn't answer). `make release` deploys the site with `make gh-docs` once `make docker-verify` passes, and a `workflow_dispatch` always deploys. Before, the merge of a version bump deployed a site whose `docker pull` and Maven coordinate failed until `make release` finished. A push that doesn't change the version deploys as it did
- `make upgrade-site` locks only versions uploaded at least 7 days ago (`SITE_COOLDOWN`), the cooldown Dependabot applies, using uv's `--exclude-newer`, and `make check-site` lists what it would change. uv records that cutoff in `uv.lock`, and `uv run --locked` without it then rejects the lock, so the target relocks with a plain `uv lock`, which drops the cutoff and keeps the versions it chose. Before, a hand upgrade locked the newest of everything, such as python-dateutil 3.0.0 three days after its upload
- The fat JARs, and so the Docker images, carry every dependency's NOTICE and license. Under the first-wins duplicates strategy, the only `META-INF/NOTICE` left was the Prometheus client's, though the Apache License's section 4(d) requires each, and one `META-INF/LICENSE` and one `META-INF/LICENSE.txt` survived of the dozens shipped, dropping among others slf4j's MIT license. `agentJar` and `proxyJar` now merge every NOTICE into `META-INF/NOTICE` (Shadow's `ApacheNoticeResourceTransformer`) and append every license text after the project's own in `META-INF/LICENSE` (`MergeLicenseResourceTransformer`), with those exact paths let through as `INCLUDE` so the transformers see every copy. Shadow's `ApacheLicenseResourceTransformer`, the usual pairing, drops the license files instead. The new `ContainersPackagingTest` checks both files in each JAR
- The Docker images create their user with UID and GID 1001 and run as `USER 1001:1001`. `adduser` picked 1001 only because the base image already has a user at 1000, so a base-image change could have moved it while the charts' `podSecurityContext` stayed at 1001, and a `USER` given by name kept Kubernetes' `runAsNonRoot` from checking it without a `runAsUser`. `ContainersPackagingTest` checks each image's user and the owner of `/app`
- Tests that couldn't fail now check what they claim. `ProxyHttpServiceTest`'s idle-timeout tests asserted only that the service existed; `idleTimeout` is now `internal`, and they assert 45s by default and 90s when configured. `ProxyGrpcServiceTest`'s keepalive test only built the server, though `docs/TESTING.md` listed keepalive as covered; the eight handshake, keepalive, and connection-age options are set by `ProxyGrpcService.applyConnectionOptions`, and a MockK test checks that each configured value reaches the server builder's own setter, and that none is set when all are left at their defaults. `SslSettingsTest` loses four tests that called only JDK APIs, left over from the `getSslContext` removal
- `ProxyTest`'s garbage-collection and failed-startup tests and `AgentTest`'s failed-startup test take the ports their proxy or agent binds from `TestPorts` (9700–9706), instead of from `ServerSocket(0)`, which released an ephemeral port that another connection could take before the service bound it. `ServerSocket(0)` is left only for the ports those tests hold open as taken
- The JVM metric groups 4.3.0 added are checked on a real `/metrics`: `NettyTestWithAdminMetricsTest` asserts that the proxy's and agent's endpoints serve `jvm_buffer_pool_used_bytes` and `jvm_compilation_time_seconds_total`, which `harness.conf` turns on, and no native-memory series, which need `-XX:NativeMemoryTracking`. common-utils' `SystemMetrics` registers each group in a registry only once, and the harness clears the default registry before each spec, so only the first spec in the JVM served them; `HarnessSetup.setupProxyAndAgent` now has `SystemMetrics` forget the registry it clears (`SystemMetrics.forget`, new in common-utils 5.2.0), so every spec's proxy and agent do. `DataClassTest` checks that each of the three flags turns on only its own export
- The test classpath's Kotest and Logback come only from the version catalog, and `kotlin-test` is gone. By default the `com.pambrose.testing` plugin also added `kotest-runner-junit5`, `logback-classic`, and `kotlin-test` at its own versions, so the test classpath took the higher of each and the catalog's, and a catalog bump depended on a matching plugin release; and the `kotlin("test")` removal in 4.1.0 never took effect, leaving `kotlin-test-junit5` and a JUnit Jupiter engine no spec uses. `build.gradle.kts` turns the three off in `pambroseTesting { }`; the test classpath loses only `kotlin-test`, `kotlin-test-junit5`, and `junit-jupiter-engine`
- `make tla-checks` checks the TLA+ tools jar against `TLA_SHA256` on every run, and downloads it again when it doesn't match. The jar was a plain file target, checked only when downloaded, so after `TLA_VERSION` and `TLA_SHA256` were bumped, local runs and `make ci` kept the old TLC while CI downloaded the new one
- Every workflow job has a `timeout-minutes`: CI's `build` job (30), `docs.yml`'s build (20) and deploy (10), and `claude.yml` (60) had GitHub's 6-hour default, which a hung harness test would have held the required `build` check for. The `Makefile` pins its Prometheus, Helm, and kubeconform images by digest as well as tag, as it did zizmor's, and `helm-lint` takes the CRD schemas from a fixed commit of datreeio's catalog (`CRD_SCHEMAS_COMMIT`) instead of its `main` branch, so neither a re-pushed tag nor a catalog change alters what CI runs without a diff. The new `CiHygieneTest` fails on a job without a timeout, a `Makefile` image without a digest, or a CRD schema URL without a commit
- Remove dead and test-only code: `ProxyHttpService`'s unused `tracing`, which with Zipkin on built a Brave `Tracing` at shutdown only to close it; `ScrapeRequestManager.addToScrapeRequestMap`, an uncapped add only tests called (they now use `tryAddToScrapeRequestMap`, the one the proxy calls); `AgentContextManager.putAgentContext`, `ProxyPathManager.allPaths`, `AgentContext.desc`, and `DashboardLayout.of`; `AgentGrpcService.shutDownChannel()`, whose comment said the heartbeat loop used it; and `BaseOptions`' three-argument `resolveBooleanOption` and legacy four-argument `resolveBoolean`. `resolveBooleanOption` was `protected` on the public `BaseOptions`, so only a subclass outside this project could have called it. `ProxyPathManager.pathCountFor`, which the Lincheck spec checks, stays: the path-limit and displacement checks now call it instead of repeating its lookup

### Dependencies

- Update common-utils 5.1.1 → 5.2.0, which embedders get transitively. It is built against grpc 1.85.1 and the Prometheus Java client 1.10.0, the versions below, and adds `SystemMetrics.forget`, which the test harness uses
- Update grpc 1.84.2 → 1.85.1, and import the grpc BOM so every grpc-java module resolves to that version. In 4.3.0, common-utils 5.1.1's grpc-utils held `grpc-netty` and `grpc-inprocess` at the 1.84.1 it was built with while `grpc-core` moved on, though grpc-java's modules must all match; common-utils 5.2.0 brings 1.85.1, and the BOM keeps the modules matched whenever the two differ. grpc-netty 1.85.1 brings Netty 4.2.17.Final, which has CVE-2026-93492 (an HTTP/2 HPACK encoder DoS) among the advisories 4.2.18.Final fixes, so the Netty override stays, now at 4.2.19.Final (see Security). grpc 1.85 still uses protobuf-java 3.25.9 and is tested with netty-tcnative 2.0.81.Final, so `protoc` and the tcnative 2.0.84.Final pin are unchanged
- Update the Prometheus Java client (`prometheus-metrics-core`) 1.9.0 → 1.10.0, the version common-utils 5.2.0 is built against, and import its BOM so the client modules common-utils brings (`prometheus-metrics-instrumentation-jvm`, the exposition formats, and the exporters) resolve to the same version as `prometheus-metrics-core` whenever the two differ
- Update Ktor 3.6.0 → 3.6.1, kotlinx-serialization 1.11.0 → 1.12.0, Jackson 2.22.3 → 2.22.4, and Logback 1.6.5 → 1.6.6
- Update build tooling: Gradle wrapper 9.8.1 → 9.8.2, Kotest 6.2.5 → 6.2.6, and the `com.pambrose` Gradle plugins (`envvar`, `kotlinter`, and `testing`) 1.1.7 → 1.1.8
- Update the documentation site's Python dependency lock (`website/uv.lock`): Zensical 0.0.70 → 0.0.72, plus certifi 2026.7.22 → 2026.10.23, Markdown 3.11 → 3.11.2, platformdirs 4.13.0 → 4.13.5, pymdown-extensions 12.2 → 12.3, and python-dateutil 2.9.0.post0 → 3.0.0, which adds tzdata 2026.5
- Update the GitHub Actions the workflows pin by commit SHA: `github/codeql-action` (`init`, `analyze` and `upload-sarif`) 4.38.2 → 4.39.1, `actions/setup-java` 6.0.1 → 6.1.0, `astral-sh/setup-uv` 10.2.0 → 10.3.2, `zizmorcore/zizmor-action` 0.6.4 → 0.7.1, and `anthropics/claude-code-action` 1.0.245 → 1.0.259

## [4.3.0] - 2026-10-12

### New Features

- Three more optional JVM metric groups under `proxy.metrics` and `agent.metrics`, off by default: `bufferPoolExportsEnabled` (`jvm_buffer_pool_used_bytes`, `jvm_buffer_pool_capacity_bytes`, `jvm_buffer_pool_used_buffers`), `compilationExportsEnabled` (`jvm_compilation_time_seconds_total`), and `nativeMemoryExportsEnabled` (`jvm_native_memory_reserved_bytes`, `jvm_native_memory_committed_bytes`), which exports nothing unless the JVM runs with `-XX:NativeMemoryTracking=summary`

### Bug Fixes

- Fix every agent's remote address reading `Unknown` on the dashboard and in the proxy's logs. `ProxyServerTransportFilter` read the address with an attribute key it created itself, which gRPC never set; it now reads gRPC's `TRANSPORT_ATTR_REMOTE_ADDR` and records `host:port`. With the transport filter disabled the address is still `Unknown`, since the peer there is the reverse proxy
- Fix a proxy that failed to start (for example, on a taken agent or HTTP port) hanging instead of exiting. `Proxy.startUp()` started its gRPC, HTTP, dashboard and cleanup services after the admin and metrics servers with no rollback, and Guava doesn't call `shutDown()` after a failed start, so those servers' threads kept the JVM alive. A failed start now stops everything it started, most recent first, and removes the shutdown hook

### Documentation

- The README's Security & TLS section and `llms.txt` point to `SECURITY.md` and GitHub's private vulnerability reporting, as the website's Security page does
- The README's Built-in Metrics section and `llms.txt` describe the opt-in JVM metric groups, including the three new ones
- `docs/TESTING.md` names `TestUtils`, where the harness's `startProxy()` and `startAgent()` helpers live, instead of a `HarnessSupport` file that doesn't exist
- The website covers this release's fixes: the Dashboard page says what an agent's remote address shows (`host:port`, or `Unknown` with the transport filter disabled), Running in Production notes that a proxy that can't start now exits with status 1 for its supervisor to restart, and Troubleshooting gains a section for the `BindException` behind that. The Monitoring page dates the three new JVM metric groups

### Build & Tooling

- The nginx reverse-proxy example (`nginx/docker/nginx.conf`) enables HTTP/2 with `http2 on;` instead of the `listen ... http2` parameter, which nginx has deprecated since 1.25.1 and warned about at every start
- The container tests no longer leave a dangling ~591MB proxy and agent image behind on every run. The fat jars are never byte-identical (`BuildConfig.BUILD_TIME` changes each build), so each run rebuilt the images and moved their stable `prometheus-proxy-test/*` tags, orphaning the previous build. `ContainerTestSupport` now removes the replaced image and its untagged classic-builder parents once the tag has moved
- Audit the GitHub Actions workflows and `.github/dependabot.yml` with zizmor 1.30.1: a new `zizmor` workflow fails a pull request on any finding and annotates it on the diff, and uploads the findings from `master`, a weekly run, and manual runs to code scanning; `make zizmor` runs the same digest-pinned image locally, with the online audits when `GH_TOKEN` or a `gh` login supplies a token. Fix the 16 findings it raised: every `actions/checkout` sets `persist-credentials: false`, so the job's token isn't left in `.git/config` for later steps or uploaded artifacts, and each Dependabot update waits a 7-day `cooldown` after its release (Dependabot security updates aren't delayed)
- `make release` gates a release before publishing anything: `make release-check` fails unless the checkout is a clean, up-to-date `master` whose GitHub CI checks have all passed, both changelogs have a section for the version and every file step 2 of `docs/RELEASE.md` bumps names it, the version isn't a pre-release, tagged elsewhere, or already on Maven Central or Docker Hub, and the GPG setup and Docker are ready. `release` then runs `make all-tests` and `make distro`, asks once, publishes to Maven Central and Docker Hub, and checks with the new `make docker-verify` that both images carry every platform and `:latest` matches the version. It used to build and push the images with no checks. The GitHub release and Homebrew tap stay manual; `release` prints both steps
- `CLAUDE.md` documents the conventions the `zizmor` check enforces, the release flow, and the `BaseOptions` resolve helpers new options should use
- Run both coverage floors in one Gradle invocation. Kover 0.9.9 gave a report variant built in the same run as another the other's filters, so `koverVerifyPerClass` ran on its own: a second CI step, which also re-ran the whole test suite, a second `make coverage-verify` command, and a build guard that refused the combination. With Kover 0.9.11 the reports come out the same either way (checked against 0.9.9, which reproduces the leak), so the guard is gone, CI runs `koverVerify koverVerifyPerClass` in its main test step, and `libs.versions.toml` notes not to go below 0.9.10
- Add a weekly `Cache Cleanup` workflow (`.github/workflows/cache-cleanup.yml`) that deletes the GitHub Actions caches no run can use again: every dated Trivy vulnerability database on `master` but the newest (about 1 GB each, a new one each day the scan runs), and the caches of closed pull requests. The caches had grown past GitHub's 10 GB limit, where its least-recently-used eviction can reach the Gradle caches on `master`, which the workflow leaves alone. It treats cache keys as untrusted, since a fork's pull request can save a cache under any key, and runs with only `actions: write` and `pull-requests: read`
- The Security workflow uploads only HIGH and CRITICAL image findings to code scanning, as its comment always said. trivy-action drops the `severity` filter for SARIF output unless `limit-severities-for-sarif` is set, so every scan from `master` and the weekly run also uploaded the base image's LOW and MEDIUM findings, most of them with no fix: 99 open Trivy alerts by 2026-10-12. The step that fails a pull request was always filtered

### Dependencies

- Update common-utils 5.0.0 → 5.1.1, whose `MetricsConfig` carries the three new JVM metric flags
- Update grpc 1.84.0 → 1.84.2. It still brings Netty 4.2.16.Final, so the Netty 4.2.18.Final override stays
- Update `netty-tcnative-boringssl-static` 2.0.81.Final → 2.0.84.Final, ahead of the 2.0.81.Final that grpc-java is built and tested with, for BoringSSL native fixes that include a use-after-free on session-key rotation and NUL bytes accepted in SNI names. tcnative 2.0.x keeps its API, so grpc and Netty use it unchanged
- Update Kotlin 2.4.20 → 2.4.21 and Logback 1.6.4 → 1.6.5
- Move the proxy and agent images' digest-pinned base from `eclipse-temurin:25-jre` to `eclipse-temurin:25-jre-noble`: the same JDK 25.0.4.1+1 on Ubuntu 24.04 LTS instead of 26.04. It is clear of the OpenSSL CVE-2026-84782 (HIGH) that the 4.2.0 images carried, as is the 2026-10-02 rebuild of `25-jre`, but Ubuntu 26.04 bundles Canonical's `pebble`, a Go binary the images never run, whose Go 1.26.7 standard library Trivy flags for three HIGH CVEs (CVE-2026-78667, CVE-2026-78669, CVE-2026-97031). Adoptium won't remove it (adoptium/containers#1064), so a digest bump couldn't clear them; the noble base doesn't include it. The images still run as the `prometheus` user (UID 1001) and publish the same four platforms
- Update build tooling: Gradle wrapper 9.8.0 → 9.8.1, the `pambrose-gradle-plugins` convention plugins 1.1.6 → 1.1.7, the BuildConfig plugin 6.1.1 → 6.1.2, Kover 0.9.9 → 0.9.11, the taskinfo plugin 3.0.2 → 3.1.0, and the versions plugin 0.64.0 → 0.66.0
- Update the GitHub Actions the workflows pin by commit SHA: `gradle/actions/setup-gradle` 6.3.0 → 6.4.0, `actions/upload-artifact` 7.0.1 → 7.0.2, `helm/kind-action` 1.15.0 → 1.15.1, and `anthropics/claude-code-action` 1.0.233 → 1.0.245
- Update the documentation site's Python dependency lock (`website/uv.lock`): Zensical 0.0.65 → 0.0.70, plus backrefs 8.0 → 8.1, charset-normalizer 3.5.1 → 3.5.2, MarkupSafe 3.0.3 → 3.0.4, platformdirs 4.12.0 → 4.13.0, pymdown-extensions 12.1 → 12.2, and tomli 2.4.1 → 2.5.0

### Internal

- Split the functions CodeScene rated hardest to maintain into focused helpers, with no behavior change: path registration and removal in `ProxyPathManager` (whose `addPath` takes `targetUrl`, `pathSource` and `identityName` as a `PathMetadata`, and whose `removePath` and disconnect sweep share one `dropAgentFromPath`), the discovery reconcile in `AgentPathManager`, the connection loop and heartbeat in `Agent`, the scrape-request and chunked-response streams in `ProxyServiceImpl`, and option resolution in `AgentOptions` and `ProxyOptions`, which now go through internal `resolveIntOption` / `resolveLongOption` / `resolveStringOption` helpers in `BaseOptions`. `ProxyRegistry.tla`'s `Unregister` action uses the removal rule `removePath` now shares with the sweep, and `make tla-checks` still passes. The agent's startup log no longer prints `scrapeTimeoutSecs` twice
- Remove the unused `SslSettings.getSslContext`

## [4.2.0] - 2026-09-26

### Breaking Changes

- Move to common-utils 5.0.0 and the Prometheus Java client 1.9.0 (`io.prometheus:prometheus-metrics-*`), replacing `io.prometheus:simpleclient` 0.16.0, which gets no further releases. Every `proxy_*` and `agent_*` series keeps its name, label names and histogram buckets. Differences on `/metrics`: the counters' and histograms' `_created` series are gone (set `IO_PROMETHEUS_EXPORTER_INCLUDE_CREATED_TIMESTAMPS=true` to bring them back); with the JVM exports on, the memory metrics put the unit last (`jvm_memory_bytes_used` → `jvm_memory_used_bytes`, `jvm_memory_pool_bytes_used` → `jvm_memory_pool_used_bytes`, and the same for `committed`, `max` and `init`), `jvm_info` is `jvm_runtime_info`, and `memoryPoolsExportsEnabled` adds `jvm_memory_pool_allocated_bytes_total`. In the text itself, labels are listed in name order and a labelled family prints no `# HELP`/`# TYPE` lines until its first series exists. The endpoint can now also answer protobuf when a scraper asks for it; the proxy's and agent's histograms stay classic-only, so no native histograms appear. Embedders get `prometheus-metrics-core` 1.9.0 instead of `simpleclient`, and the embedded agent's metrics register in the 1.x `PrometheusRegistry.defaultRegistry`

### Security

- Raise the Netty that grpc-netty 1.84.0 brings, 4.2.16.Final (CVE-2026-75595, critical), to 4.2.18.Final, and the Jackson that Dropwizard's `metrics-json` brings, 2.12.7 (CVE-2025-52999 and CVE-2026-54512/54513, high), to 2.22.3. Both were in the proxy and agent fat JARs and Docker images. `netty-tcnative` stays at the version grpc is tested with, since its classes must match its natives
- Add `SECURITY.md`: report vulnerabilities privately through GitHub's private vulnerability reporting, and check the documented defaults (the open agent port without a token or mutual TLS, the unauthenticated admin, metrics, and dashboard ports) first

### New Features

- The proxy and the agent are available from Homebrew: `brew install pambrose/tap/prometheus-proxy` and `brew install pambrose/tap/prometheus-agent` install `prometheus-proxy` and `prometheus-agent` commands that run the release JARs on `openjdk@25`, the runtime the Docker images ship, and `brew services` definitions that run them with a starter config in `$(brew --prefix)/etc/`. The formulae's sources are in `etc/homebrew/`; `make homebrew-formulae` renders them for a published release into a clone of `pambrose/homebrew-tap` (step 9 of `docs/RELEASE.md`)
- Helm charts for the proxy and the agent, in `charts/prometheus-proxy` and `charts/prometheus-agent`. They wire the admin-endpoint probes, run as a non-root user with a read-only root filesystem, and optionally add a gRPC LoadBalancer Service for agents in other clusters, a Prometheus Operator ServiceMonitor, an agent token from a Secret, TLS from a Secret, and, for the agent, a discovery ConfigMap it re-reads without restarting. The website's Kubernetes page has a Helm section
- The Prometheus alerting rules from the Grafana page ship as `grafana/alerts.yml`, for Prometheus' `rule_files`; the page includes the file, so the two can't drift
- The Grafana dashboards: the proxy dashboard has Job and Instance pickers, so two proxies (a high-availability pair, or two environments) no longer add up in every panel; the agents dashboard has an Unsuccessful Scrapes by Agent panel and units on its rate panels; both refresh every 30s instead of 5s. `grafana/alerts.yml` adds `ProxyDown` (`up{job="prometheus-proxy"} == 0`), since every other rule needs the proxy's metrics to fire, and its agent rules name the agent by `job` rather than `launch_id`. `DashboardMetricNamesTest` checks that every dashboard query uses its pickers

### Bug Fixes

- Fix the proxy and agent JARs printing about 30 lines of logback internal status (`|-INFO in ch.qos.logback...`) before their own output on every start, which landed in Docker and service logs. The bundled `logback.xml` set `scan="true"`, which logback can't honor for a config inside a JAR, so it recorded two WARNs, and a WARN makes logback print its whole status list. The bundled config no longer sets `scan`; it never reloaded anything. A config supplied with `-Dlogback.configurationFile` is a file on disk and can still set `scan="true"` to reload edits, as `logback/docker-logback.xml` does
- Fix the proxy and agent JARs printing `kotlin-logging: initializing... active logger factory: Slf4jLoggerFactory` to stdout ahead of their own output. kotlin-logging prints it when the first logger is created, which for `Agent` and `Proxy` happens in their `GenericService` superclass's static initializer, before `main` can run. Each JAR's `Main-Class` is now a small launcher (`io.prometheus.agent.AgentLauncher`, `io.prometheus.proxy.ProxyLauncher`) that turns the line off and then calls `Agent.main` or `Proxy.main`. An explicit `-Dkotlin-logging.logStartupMessage` or `KOTLIN_LOGGING_STARTUP_MESSAGE` still decides. Launching `io.prometheus.Agent` or `io.prometheus.Proxy` directly, and the embedded agent, are unchanged
- Fix the Grafana dashboards, the alert rules on the Grafana page, and the PromQL examples, which queried seven counters by their bare names (`proxy_connect_count`, `proxy_eviction_count`, `proxy_heartbeat_count`, `proxy_scrape_requests`, `agent_scrape_request_count`, `agent_scrape_result_count`, `agent_connect_count`). A counter is exposed only as `<name>_total`, so those panels and alerts showed no data. They now use the `_total` names, which the metrics tables and the counters' declarations in the source use too, and `DashboardMetricNamesTest` checks every query against the series the proxy and agent expose and that every counter is declared with its `_total` name
- Remove the `proxy.metrics.grpc` and `agent.metrics.grpc` settings (`metricsEnabled` and `allMetricsReported`). The config reference and the monitoring docs listed them as optional gRPC metrics, but nothing ever read them. A config that still sets them loads as before, and the keys stay ignored
- Fix the agents dashboard's Agent Count, which its thresholds colored red for every count, and which showed no data rather than 0 when no agent reported
- Fix `-u`/`--usage` printing nothing when the proxy or agent JAR ran in a terminal on Java 17. JCommander wrote the usage with `print`, which the console's writer doesn't flush, so the process exited before the text appeared; it is now written with `println`. `-u` and `-v` also print only the usage or the version now: `Proxy.main` and `Agent.startSyncAgent` handle both flags before the startup banner, so neither flag logs the banner or anything else first, and an invalid option is reported before the banner too
- Fix the proxy logging at every start that `AgentContextCleanupService` "was added after Proxy was initialized". The stale-agent cleanup service registered itself only when the proxy started, after the proxy's service manager had been built, so the manager's failure logging and the admin `all_services_healthy` health check left it out. It is now registered while the proxy is built, and only when it will run: a registered cleanup service that never started would hold `all_services_healthy` unhealthy

### Documentation

- The website's Quick Start, the README, and `llms.txt` now show how to run the proxy and agent in the background for each way of running them: `nohup` with a log and a PID file for the JARs, `brew services` for Homebrew, and `docker run --detach --restart unless-stopped` for Docker. The Docker page gains a Running in the Background section, including how to manage and upgrade a detached container, and background commands for Docker Compose. The production page gains a Running as a service section: which supervisor to use for each way of running them, and a systemd unit for the JARs (with `SuccessExitStatus=143`, since the JVM exits with 143 on SIGTERM)
- The Docker page's production proxy example combined `--rm` with `--restart unless-stopped`, which Docker rejects. It and the production agent example now run detached under a restart policy
- The monitoring pages give the JVM metric names under the Prometheus Java client 1.x, and the embedded-agent page says which registry the embedded agent's metrics register in
- Fix the website Quick Start's Build from Source tab, which ran `./gradlew shadowJar`, a disabled task, so it built no JARs; it now runs `./gradlew agentJar proxyJar`. The Docker tab's platform list adds `ppc64le`, which the images are built for
- The website's Security page has a Reporting a Vulnerability section, pointing to GitHub's private vulnerability reporting and `SECURITY.md`
- The embedded-agent page has an Upgrading from 4.1.x section: the move to the Prometheus Java client 1.x, bridging a host's 0.x metrics into the 1.x registry with `prometheus-metrics-simpleclient-bridge`, `simpleclient` no longer arriving through the agent, and the `/metrics` changes
- The monitoring docs scrape each agent's own metrics through the proxy, one job per agent, instead of directly at `agent-host:8083`, which the firewall between them blocks; the agents dashboard tells agents apart by `job`. They also correct the Grafana import steps (the dashboards have no datasource prompt; pick it in the dashboard), the claim that zero heartbeats means agents are disconnected (agents heartbeat only when idle), the `path` variable's reach, the agent counters' `type` values (adding `unsuccessful`, `invalid_path`, and `dropped`), and the metric-flow diagram. The README lists the metrics endpoints at `/metrics`, not `/proxy_metrics` and `/agent_metrics`

### Build & Tooling

- CI now model-checks the TLA+ specs: a `tla` job in `ci.yml` runs `make tla-checks` beside the build on every pull request and push to `master`
- Add a `Lincheck` workflow (`.github/workflows/lincheck.yml`) that runs `make lincheck-tests` on demand. The specs take several minutes, so they stay out of the CI build
- `make tla-checks` now checks the downloaded `tla2tools.jar` against a pinned SHA-256 (`TLA_SHA256` in the Makefile) and refuses a download that doesn't match, since CI now runs it
- Fix a flaky `ProxyWebDashboardTest` spec, "an oversized message should close the session", which failed a CI run with `expected:<TOO_BIG> but was:<CLOSED_ABNORMALLY>`. Ktor rejects an oversized frame on reading its header and closes the socket with the rest of the frame unread, so the kernel resets the connection, and a reset that beats the TOO_BIG close frame to the client surfaces as an abnormal close. The spec now accepts either code and then checks that a fresh session still renders; with the frame cap removed it still fails
- Add a `Security` workflow (`.github/workflows/security.yml`). Trivy scans the proxy and agent images on every pull request, on pushes to `master`, and weekly, and fails on a HIGH or CRITICAL vulnerability that has a fix; CodeQL analyzes the Kotlin code. Findings from `master` and the weekly run go to code scanning
- The container tests run on pull requests too, not only after a merge, so a change that breaks the fat JARs, the images, or the scrape path shows up before it merges
- CI checks `grafana/alerts.yml` with `promtool` (`make check-rules`), and `DashboardMetricNamesTest` reads the alerting rules from that file instead of extracting them from the Grafana page
- The GitHub release carries the sources JAR (`prometheus-proxy-<version>-sources.jar`) as well as the two fat JARs
- CI lints the Helm charts and validates their rendered manifests (`make helm-lint`), and installs both charts into a kind cluster with the commit's images and scrapes through them (`scripts/helm-smoke-test.sh`, in the container-tests workflow)

### Dependencies

- Update common-utils 4.1.0 → 5.0.0 and the Prometheus Java client `simpleclient` 0.16.0 → `prometheus-metrics-core` 1.9.0
- Netty 4.2.16.Final → 4.2.18.Final and Jackson 2.12.7 → 2.22.3, overriding what grpc-netty and Dropwizard `metrics-json` bring (see Security)
- Update Logback 1.6.3 → 1.6.4 and the dashboard's htmx 2.0.10 → 2.0.11
- Update the nginx reverse-proxy example image (`nginx/docker/Dockerfile`) and the container tests' nginx stub from `nginx:1.29-alpine` to `nginx:1.31-alpine`
- Update build tooling: Gradle wrapper 9.7.1 → 9.8.0 and the `pambrose-gradle-plugins` convention plugins 1.1.5 → 1.1.6
- Add `kaml` 0.104.0 as a test dependency, to read `grafana/alerts.yml`; the fat JARs keep the 0.79.0 that Ktor's OpenAPI module brings
- Update the documentation site's Python dependency lock (`website/uv.lock`): Zensical 0.0.63 → 0.0.65, which adds the `pathspec` transitive dependency, plus Markdown 3.10.3 → 3.11, pymdown-extensions 12.0.1 → 12.1, and platformdirs 4.11.12 → 4.12.0

## [4.1.0] - 2026-09-23

### Security

- **The proxy now accepts a scrape result only from the agent the scrape was sent to.** `writeResponsesToProxy` and `writeChunkedResponsesToProxy` looked the waiting request up by `scrapeId` alone, and scrape IDs come from one process-wide counter, so any authenticated agent could answer, fail, or disrupt the chunked transfer of a scrape that was sent to a different agent. A result, a failure, and each chunked `HEADER`, `CHUNK`, and `SUMMARY` message are now checked against the agent that owns the scrape; a message for another agent's scrape is dropped and logged at WARN, and the rest of the stream is still processed. With the transport filter enabled the check compares the connection's transport-assigned `agentId`; with `transportFilterDisabled` it falls back to the auth-identity binding below. A result for a scrape that is no longer tracked takes the existing missing-request handling
- **Heartbeats are now bound to the connection that sends them.** `sendHeartBeat` was the one agent RPC with no binding in any mode, so any caller could send heartbeats naming another agent's `agentId` and keep a dead agent's context from ever being evicted by stale-agent cleanup. It now applies the same connection check as the other agent RPCs: a heartbeat naming a different agent returns `valid = false` with a reason and does not refresh that agent's activity time
- **With `transportFilterDisabled`, agent calls are now bound to the auth identity the agent connected with.** That mode (used behind an nginx reverse proxy) has no transport-assigned `agentId`, so the connection binding added in 4.0.0 allowed every call: an authenticated agent could read another agent's scrape requests — including the auth header Prometheus sent with the scrape — unregister its paths, or remove its context by closing a stream. The proxy now records the auth identity presented at connect on the new agent context, and `registerAgent`, `registerPath`, `unregisterPath`, `readRequestsFromProxy`, and `sendHeartBeat` reject a call naming that agent under a different identity — `valid = false` with a reason, or `PERMISSION_DENIED` for `readRequestsFromProxy`, which now rejects before its stream cleanup can remove the context. A rejected call does not refresh the agent's activity time
- **Limitation of the identity binding:** it is only as fine-grained as the identities. Calls are bound only when agent auth is configured (`proxy.auth` or `proxy.agentToken`); with neither, the agent port stays open and calls are unbound, as before. Agents that share one identity remain indistinguishable from each other in filter-disabled mode — including every agent on the legacy `proxy.agentToken`, which maps to a single allow-all identity — so separating agents behind a reverse proxy requires a distinct `proxy.auth` token per agent. Deployments with the transport filter enabled are bound by connection and unaffected by this limit
- **Startup warnings now reflect whether agent auth actually works.** The proxy's "agent gRPC port is unauthenticated" warning treated a configured trust store as mutual TLS even when TLS was off — the gRPC server ignores a trust store without a certificate and key, so the port stayed plaintext with no client-certificate check and no warning. Mutual TLS now counts only when TLS is enabled and a trust store is set. The proxy also warns when agent tokens (`proxy.agentToken` or `proxy.auth` identities) are configured without TLS, and the agent warns when its `agentToken` is set but its channel is plaintext, since in both cases tokens are sent in cleartext
- **Credentials in scrape target and config URLs no longer leave the agent or reach its logs.** A target URL such as `http://user:pass@host/metrics?api_key=…` was sent to the proxy unredacted, where the dashboard and `/debug` showed it, and the agent logged it at INFO when a path was configured, registered, or unregistered and in its path listing, and at DEBUG on every scrape (`Fetching PathContext(... url=...)`). HTTP client exception messages also embed the request URL, and those were logged at WARN on every failed scrape and sent to the proxy as the failure reason even with debug off, while the failure's stack trace, logged at DEBUG, printed the raw message again. The agent now redacts userinfo and query values everywhere a target URL is sent, logged, or rendered, including inside exception messages; a failed scrape's redacted WARN line, which carries the exception type and message, is now its only log; the proxy also redacts target URLs from agents that predate this change; and the per-request DEBUG trace no longer dumps the scrape request, which carried Prometheus's `Authorization` header. A config URL that fails to load (`--config http://user:pass@host/agent.conf`) is redacted too, in the ERROR log and in the `ConfigLoadException` an embedded host catches. When the exception's cause carried the URL in its message, the cause is now a stand-in exception with the redacted message and the original stack trace, so a host that checks `cause is ConfigException` no longer matches it
- **gRPC reflection is now off by default, and when enabled it requires agent authentication.** The reflection service let any peer that reached the agent port list and describe every service, method, and message type, and it was registered outside the agent-auth interceptor, so it stayed open even when agent tokens or `proxy.auth` identities were required. `proxy.reflectionDisabled` now defaults to `true`; set it to `false` (`REFLECTION_DISABLED=false`, or `-Dproxy.reflectionDisabled=false`) to enable reflection. When agent authentication is configured, reflection calls must present a valid `agent-token`, like every other call on the agent port, and fail with `UNAUTHENTICATED` without one. Agent authentication is now installed once for the whole agent port rather than per service, so a service registered there later is covered too. A tool such as `grpcurl` that relied on reflection being on needs the setting, and a token when the proxy requires one
- **A `proxy.auth` identity can no longer take over a path another identity's live agent serves.** A non-consolidated registration silently replaced the path's current owner, so an identity whose path patterns overlapped another's could replace that identity's metrics. The takeover is now allowed only when both agents connected with the same identity, which keeps redeploys working, or when the current owner is no longer valid; otherwise `registerPath` returns `valid = false` with a reason and the proxy logs a WARN. With no agent auth, or only the legacy shared `proxy.agentToken`, all agents share one identity and nothing changes. Consolidated paths are now covered by the same rule: a consolidated path records the identity that registered it, and an agent of another identity is refused while valid agents still serve it, joining once they disconnect. **If you run consolidated agents under different `proxy.auth` identities, they can no longer share a path** — put them on one identity. With no agent auth, or the legacy shared token, every agent has the same identity and consolidated mode is unchanged. The legacy token can no longer take over a path a live `proxy.auth` identity serves, and vice versa. When moving agents between identities, stop the old agent before starting its replacement where you can: the new agent retries a rejected static path (see Behavior Changes), but agents from 4.0.1 or earlier retry with every path down while the old agent is connected
- **The dashboard can refuse requests for unknown host names, against DNS rebinding.** An attacker who points their own DNS name at the dashboard's address gets a browser to send that name as both Origin and Host, which the WebSocket Origin check allows. The new opt-in `proxy.dashboard.allowedHosts` makes the dashboard answer only to the listed names, IP addresses, `localhost`, and the hosts of `allowedOrigins`; any other Host gets a 403 on every route and is logged at INFO, like a refused Origin. It is empty, and the check off, by default
- **The agent no longer follows a scrape target's redirect to another origin, or sends that origin the target's credentials.** Ktor's redirect handling followed any redirect and sent every hop back through the Basic auth plugin, which answers a 401 challenge from whatever host sent it. A target -- or an open redirect reached through query parameters that any HTTP caller can forward via the proxy -- could send the agent to another host that then received the `user:pass` configured for the target, or to an internal address whose response came back through the proxy's unauthenticated scrape port. The agent now follows a redirect only to the target's own scheme, host, and port; any other redirect is returned as its 3xx status and logged at WARN. An `http` → `https` redirect on the same host counts as another origin, since the scheme differs. **A target that redirects to a different host or port now fails to scrape** -- point its `url` at the final location
- **Agent labels can no longer set Prometheus meta labels in service discovery.** Only `__metrics_path__`, `agentName`, and `hostName` were protected, but in HTTP service discovery a target's labels override the scrape config's `__scheme__`, `__scrape_interval__`, `__scrape_timeout__`, and `__param_*`, so an agent could change how Prometheus scrapes it. Every `__`-prefixed agent label is now dropped. The new `proxy.service.discovery.reserveJobAndInstanceLabels` (default `false`) also drops `job` and `instance`, so one `proxy.auth` identity can't label its targets as another's. The warning about dropped labels moves from every service-discovery poll to once, when the path registers
- **The scrape port no longer serves a target's response as HTML or script.** The proxy served whatever `Content-Type` the target sent, from its own origin, so a compromised target could return a page that ran in an operator's browser with access to every other path. Only the exposition types (`text/plain`, `application/openmetrics-text`, and the protobuf format) pass through; anything else is served as `text/plain`. Scrape-port responses also carry `X-Content-Type-Options: nosniff` and `Content-Security-Policy: sandbox`
- **The proxy limits what one agent connection can register.** An identity limited to `team-a-*` could still register unlimited matching paths, each adding a path-map entry, a service-discovery target, and per-path metric series, with a path and its labels bounded only by gRPC's 4 MiB message limit. The new `proxy.internal.maxPathsPerAgent` (default 20,000), `maxPathLength` (512 characters), and `maxLabelsSizeBytes` (8 KiB) refuse registrations past them, `0` turning each off. A path over the count limit is refused with the new `PathRejectionCause` `PATH_LIMIT_REACHED` (an additive proto change); an over-long path or over-large labels with `INVALID_PATH`. The agent logs either once and doesn't retry, as an older agent does with a cause it doesn't recognize. The proxy warns when an agent reaches 80% of the count limit
- **A connection that hasn't authenticated no longer appears as a connected agent.** The transport filter creates an agent context for every HTTP/2 connection before any call is authenticated, and that context was logged at INFO, counted in `proxy_agent_map_size`, listed on the dashboard and health checks, and announced as `AgentConnected`, so anyone who could reach the agent port could flood the logs and the dashboard with a connection loop even with agent auth on. The context now stays pending until the connection's first authenticated call, `connectAgent`; a connection that closes before then is logged at DEBUG and never announced as disconnecting either. `AgentConnected` therefore fires at `connectAgent` rather than at transport setup

### Behavior Changes

- **A proxy rejecting one static path no longer disconnects the agent.** A `registerPath` rejection at connect time (`valid = false` — for example, the agent's identity is not authorized for that path) threw `RequestFailureException` out of path registration and ended the connection, so the agent reconnected forever with *every* path down. Each rejected `pathConfigs` entry is now logged at WARN and skipped, and the remaining paths still register and serve. Transport failures still end the connection. The `Disconnected from proxy … after invalid response` log is raised from INFO to WARN
- **A proxy that rejects every static path now triggers failover.** When the agent has at least one `pathConfigs` entry and the proxy rejects all of them, none for a cause that can clear, the connection attempt fails and the agent moves to the next endpoint in its proxy list, exactly as for a failed connect. A partial rejection stays connected (above), as does a rejection of every path when at least one can clear — a path a live agent of another identity holds, say — so the retry task below registers it once the conflict clears, and the agent's discovered paths still register meanwhile. If a later retry finds that none of those rejections can clear after all, leaving no static path registered and discovery off, the agent ends the connection and reconnects or fails over rather than idling on a proxy that serves none of its paths. An agent with no static paths (discovery-only) is unaffected. A single-endpoint agent keeps retrying its one proxy
- **The agent fails back to the primary proxy only after a registered connection drops.** 4.0.0 counted an attempt as connected once the proxy assigned an `agentId`, which happens before registration, so a proxy that accepted the connection but rejected the agent's registration sent the agent back to the head of the list on every retry — an agent whose primary behaved that way retried it forever and never reached a standby. Failback now requires that the previous attempt finished registering the agent and its static paths; a failed connect or a rejected registration fails forward to the next endpoint. The list is still a priority order: after a registered connection drops, the next attempt returns to the head, so a recovered primary is picked up as before
- **A silently dropped connection is now detected in about 16 seconds instead of about 90.** A heartbeat inherited the full 30s unary deadline, so on a half-open connection each of the three heartbeats allowed before a reconnect waited out that deadline, and the agent noticed only after the proxy's 60s eviction. A heartbeat's deadline is now the heartbeat interval (`agent.internal.heartbeatMaxInactivitySecs`, default 5s), capped at `agent.grpc.unaryDeadlineSecs` and never below 1s. With unary deadlines disabled, heartbeats have no deadline either, as before
- **The proxy now limits queued and in-flight scrape requests.** Any client that could reach the scrape port could queue unbounded scrapes, each becoming a fetch by an agent and a buffered response in the proxy. Each agent's queue is now capped at twice `proxy.internal.scrapeRequestBacklogUnhealthySize` (50 by default), and scrapes in flight across all agents at `proxy.internal.maxInFlightScrapeRequests` (new, default 1000). A scrape beyond either limit is refused at once with `503 Service Unavailable`, recorded under the outcome `agent_backlog_full` or `proxy_in_flight_limit`. The scrape port's bind address is also configurable through the new `proxy.http.host` (default `0.0.0.0`, unchanged)
- **The dashboard now limits what an untrusted browser or client can do with it.** Its listen address is configurable through the new `proxy.dashboard.host` (`--dashboard_host`, `DASHBOARD_HOST`; default `0.0.0.0`, unchanged), and the proxy warns at startup when the dashboard is enabled on all interfaces. A WebSocket handshake from a foreign browser origin is refused with 403, so a page on another site can no longer read the dashboard through an operator's browser; the dashboard's own host is always allowed, and the new `proxy.dashboard.allowedOrigins` adds others, such as a reverse proxy's public origin. Sessions are capped at the new `proxy.dashboard.maxSessions` (default 50), and a session over the cap is closed with code 1013 (try again later). The WebSocket now sends pings and closes a session that sends a frame over 64 KiB or stops reading its pushes, and a browser message re-renders the recent snapshot instead of collecting a new one under the lock every scrape takes. The Origin check does not stop DNS rebinding; binding to a private address does
- **`Agent.startAsyncAgent` now waits for the agent to start and throws if it cannot.** It returned its handle right after starting the service, so a startup failure (such as an admin or metrics port already in use) left the host holding a handle to a failed agent, whose `shutdown()` then threw `IllegalStateException`. It now returns once the admin and metrics servers are up (it still does not wait for a proxy connection) and throws `IllegalStateException`, with the startup failure as its cause, when startup fails. A failed startup now also releases the gRPC channel, the HTTP client cache, and any admin, metrics, or Zipkin service it had already started, which previously stayed open for the life of the JVM; `EmbeddedAgentInfo.shutdown()` is safe on a failed agent; and the HTTP client cache's cleanup coroutine starts with the first scrape rather than at construction, so an agent whose construction fails part-way (for example on a bad TLS file path) no longer leaves it running
- **The agent rejects a chunk size or gzip threshold too large for one gRPC message.** The proxy keeps gRPC's default 4 MiB inbound message limit, so a chunk above it, or an unzipped scrape under a gzip threshold above it, ended the agent's write stream on every scrape and dropped every in-flight result on the connection. `agent.chunkContentSizeKbs` (`--chunk`) is now limited to 4032 and `agent.minGzipSizeBytes` (`--gzip`) to 4128768 (4 MiB less 64 KiB), and a larger value fails at startup
- **Per-path metric series are removed when a path goes away.** `proxy_scrape_request_latency_seconds` and `proxy_scrape_response_bytes` are labelled by `path`, and nothing removed a path's series, so with discovery creating and retiring paths every path ever scraped stayed in memory and on `/metrics`. A path's series are now removed when its last registration goes away, whether it is unregistered or its agent disconnects; a consolidated path keeps its series while any agent still serves it. The proxy tracks the series each path records and removes exactly those, rather than reading both histograms back with `collect()` -- every sample of every path, inside the path-map lock every scrape takes -- which stalled scraping when an agent with many paths disconnected from a busy proxy. A path's series are recorded only while it is registered, so a scrape that finishes after its path is removed -- one failed by the disconnect that removed it, or in flight during an unregister -- can't re-create them
- **The agent stops a scrape at the scraping client's timeout.** Prometheus sends its scrape timeout in the `X-Prometheus-Scrape-Timeout-Seconds` header. The proxy now forwards it to the agent in a new optional `ScrapeRequest` field, `scrape_timeout_millis`, and the agent ends the scrape at the shorter of that and `agent.scrapeTimeoutSecs`, so a target slower than Prometheus's `scrape_timeout` yields `upstream_timed_out` (408) at that deadline instead of the agent finishing a scrape nobody is waiting for. To scrape a slow target, raise `scrape_timeout` in Prometheus as well as `scrapeTimeoutSecs`. The field is additive: an older agent ignores it, an older proxy never sets it (so the agent keeps using only `scrapeTimeoutSecs`), and a request without the header is unaffected
- **An agent retries a static path the proxy rejected, instead of leaving it unregistered until it reconnects.** A rejected static path, for example one that a live agent of another identity still serves, was skipped at connect and never tried again for the life of the connection, so its target returned 404 even after the conflict cleared. The agent now retries rejected static paths while it stays connected -- first after `agent.internal.rejectedPathRetrySecs` (new, default 10), then on the backoff described below -- and registers each once the proxy accepts it. Only a rejection that can clear is retried. The proxy reports why it rejected a path in a new optional `RegisterPathResponse` field, `rejection_cause` (a `PathRejectionCause` enum), and the agent retries only the causes that clear once a live agent holding the path leaves: `HELD_BY_ANOTHER_IDENTITY` and `CONSOLIDATION_MISMATCH`. A rejection for any other cause, such as `NOT_AUTHORIZED` for a path the agent's identity isn't authorized for, is logged once and not retried, so it isn't rejected again on the proxy every interval. So is a rejection from a proxy predating the field, which sends no cause, or with a cause the agent doesn't recognize. A retryable rejection is logged at DEBUG on each repeat, and a failed retry does not end the connection. Once every rejected static path has registered, the retry task stops polling for the rest of the connection. Path discovery skips a discovered entry for any path configured in `pathConfigs`, even while that static path is unregistered, so the static path keeps priority
- **A discovered path the proxy rejects for a cause that can't clear is no longer retried on every reconcile.** Discovery tried every failed registration again on each poll (every `agent.discovery.reconcileIntervalSecs`, default 30), so a path the proxy would never accept, such as one the agent's identity isn't authorized for, logged a WARN with a stack trace on the agent and a rejection on the proxy every interval. Discovery now uses the proxy's `rejection_cause` as static paths do: an entry rejected for a cause that can't clear is tried again only when its URL or labels change, when it leaves the discovery file and returns, or after a reconnect. A rejection is logged once, without a stack trace. A retryable one is retried on the backoff described below, starting at `reconcileIntervalSecs`, and its repeats are logged at DEBUG
- **The proxy reports a rejected path registration once per agent connection, instead of on every retry.** An agent retries a rejection that can clear -- a path a live agent of another identity holds, or a consolidated/non-consolidated mismatch -- on a backoff (see below), and before that at every `agent.internal.rejectedPathRetrySecs` or every discovery reconcile, and the proxy logged each attempt, so one lasting conflict wrote thousands of lines a day. The first rejection of a path for a connection is now logged at WARN and an identical repeat at DEBUG. **A consolidated/non-consolidated mismatch, which was logged at ERROR, is now logged at WARN**, like the other rejection a conflict between agents causes: check any alerting that keys on those ERROR lines. The record is forgotten once the path registers, so a conflict that re-forms is reported again, and it lives on the agent's connection, so a reconnecting agent is told afresh. An agent from 4.0.1 or earlier reconnects on any rejection, which is a new connection, so its retries still log each time
- **An agent now backs off when the proxy keeps rejecting a path.** A rejection that can clear was retried at a fixed interval — every `agent.internal.rejectedPathRetrySecs` (default 10) for a static path, every `agent.discovery.reconcileIntervalSecs` (default 30) for a discovered one — so a conflict that lasted cost the proxy a round trip per rejected path per interval for the life of the connection: about 360 an hour for one static path. The first retry still comes one interval after the rejection, and each further rejection doubles the wait, up to the new `agent.internal.rejectedPathRetryMaxSecs` (default 300, five minutes), which brings that to roughly a dozen an hour. The trade is recovery latency: once the conflict clears, the path registers on the next due retry, up to that cap later; lower the cap to notice sooner, or set it at or below the retry interval to turn the backoff off, which the agent then logs at startup. The wait is named in the rejection log (`retrying in 40s`), and it starts over once the path registers, when a discovered entry's URL or labels change, or on reconnect. A failure that is not a rejection — a transport error, say — never reached the proxy, so it keeps the reconcile's own pace
- **The fat JARs now use OpenSSL (BoringSSL) for TLS instead of the JDK's implementation.** common-utils 4.1.0's `grpc-utils` declares `netty-tcnative-boringssl-static` together with its per-platform native artifacts, which Gradle resolves, so `prometheus-agent.jar` and `prometheus-proxy.jar` now bundle BoringSSL for Linux (x86_64, aarch_64), macOS (x86_64, aarch_64), and Windows (x86_64), and gRPC's Netty transport builds its TLS contexts on it there; on any other platform it falls back to the JDK's TLS, as before. The Docker images are glibc-based (`eclipse-temurin`), so they use OpenSSL too. Each fat JAR grows by about 8 MB (41 MB → 49 MB): about 6 MB is the natives, and most of the rest is the OpenAPI, server-auth, and YAML modules that Ktor 3.6.0's server now depends on. An application that embeds the agent now gets the same natives whether it is built with Gradle or Maven. Certificates, keys, and the TLS options are used as before, but anything that differs between the two providers, such as the default cipher suites, now follows BoringSSL
- **Scrapes the proxy fails itself are no longer reported as target errors.** An agent disconnecting, being evicted, or being displaced mid-scrape, the proxy shutting down, a chunk or summary failing validation, and a response the proxy could not process all completed the waiting request as a 502 labelled `upstream_error` -- indistinguishable from a target returning 5xx -- in `proxy_scrape_requests`, the latency histogram, `/debug`, and the dashboard. The proxy now records why it failed a scrape: `agent_disconnected` (503, the same outcome as a disconnect before the request was queued), `proxy_stopped` (503, as for a scrape that arrives during shutdown), or the new `invalid_response` (502). `upstream_error` now means only a status the target returned. **Alerts or dashboards that count `upstream_error` will see fewer of them, and those outcomes' status changes from 502 to 503 for disconnects and shutdowns.** The metrics documentation is corrected to match: `proxy_not_running` is `proxy_stopped`, `missing_path` (a scrape of `/`) is listed, `invalid_path` and `no_agents` describe what they actually count, and `proxy_scrape_request_latency_seconds` lists its `outcome` label
- **A few settings that misbehaved now fail at startup.** `proxy.internal.scrapeRequestBacklogUnhealthySize` must be at least 1, and so must `proxy.dashboard.refreshIntervalSecs` when the dashboard is enabled. Each agent's queue is capped at twice the backlog size, so 0 answered every scrape with 503 `agent_backlog_full`; a refresh interval of 0 spun the dashboard's push loop on a thread at 100%
- **Two `agent.filters` entries for the same path now fail at startup.** Filters are keyed by path, so the second silently replaced the first, and an operator who split allow and deny rules across two entries lost one of them
- **`proxy_scrape_request_latency_seconds` buckets now reach 90s** (adding 15, 30, 60, and 90), so a scrape that runs to the agent's default 15s or the proxy's default 90s timeout lands in a bucket instead of `+Inf`. Queries over the histogram see four new `le` values

### Bug Fixes

- Fix three discovery problems logging a WARN on every reconcile. A discovered path that collides with a static path, a path the discovery file lists twice, and a missing or malformed discovery file (whose WARN also carried a full stack trace) each repeated every `agent.discovery.reconcileIntervalSecs` -- about 2,880 times a day at the default 30s -- for as long as the problem lasted. Each is now logged at WARN when it first appears or changes, naming every colliding or duplicated path, at DEBUG while it repeats, and at INFO once it clears; a reconnect reports them afresh
- Fix a path registered with a leading slash being advertised but unscrapable. The proxy stored it as `/metrics` while the scrape route looks up `metrics`, so service discovery listed it and every scrape of it answered 404 `invalid_path`; `/metrics` and `metrics` were also separate paths that the identity and consolidation checks never compared, and `/` alone registered. Paths are now stored, looked up, and removed without their leading slash, and `/` alone, `//`, or a path with two leading slashes such as `//foo` is rejected as an invalid path, like any other multi-segment path. The in-tree agent already strips the slash, so this took an older or custom agent
- Fix scrapes of a target that serves protobuf arriving corrupted. With native histograms enabled, Prometheus's `Accept` header asks for `application/vnd.google.protobuf` first, and the agent forwarded it unchanged, so a target that supports protobuf answered in binary. The agent and proxy carry a scrape as text -- the agent decodes a small body as UTF-8, and the proxy turns every body into a `String` -- so Prometheus received a corrupted body under the protobuf `Content-Type` and failed the scrape. The agent now drops the protobuf entry from the `Accept` header, leaving the text and OpenMetrics offers (or sending no `Accept` if nothing else was offered), so the target answers in text. Native histograms, which Prometheus receives only as protobuf, therefore aren't available through the proxy
- Fix a repeating failure to register a discovered path logging a full stack trace on every reconcile. Only a proxy *rejection* was recorded, so any other failure -- a transport error, say -- printed a fresh trace every `agent.discovery.reconcileIntervalSecs` for as long as it lasted. The first is still logged in full; an identical repeat is logged at DEBUG, and the path is still retried, since such a failure can clear
- The agent's `/debug` page now shows what discovery did: the paths it registered, and the entries it skipped as unusable. It listed only the static `pathConfigs`, so a discovery-only agent showed nothing, and a skipped entry appeared only in the log line written when the file was first read
- Fix a whitespace-only `path` or `url` being accepted where an empty one is refused. The registration guards on both sides required non-*empty* values, so a `path` of `"   "` registered on the proxy and could never be scraped -- the scrape route answers a blank path with a 404. Every guard now requires a non-blank value, and a blank `pathConfigs` entry is skipped at startup (with a warning naming it) rather than failing the connect attempt, which would have reconnect-looped the agent over one config typo
- Fix a discovery entry with a blank `path` or `url` logging a stack trace on every reconcile. Such an entry parses, but `doRegisterPath` requires both, so registration threw every `agent.discovery.reconcileIntervalSecs` (default 30) for as long as the file kept it -- and two blank paths also collided as duplicates of the same empty path. The entry is now skipped where the file is read, the rest of the file still applies, and the skip is reported once, until the set of skipped entries changes
- Fix the agent ignoring a transport-filter setting given outside the config file. `Agent.run()` read `transportFilterDisabled` from the config-file value while the gRPC service read the resolved option, so `--tf_disabled` or `TRANSPORT_FILTER_DISABLED` without a matching config entry made the agent send the wrong connect RPC, which the proxy rejected as a configuration mismatch. Both now read the resolved option
- Fix a root-mounted dashboard (dashboard path `/` or empty) emitting protocol-relative links. Sub-routes were joined as `//paths` and `//events`, which a browser resolves as a URL on a host named `paths` or `events`. The route base is now normalized once and shared by the router and the page renderer
- Fix the agent throwing from a gRPC listener callback when the proxy's `agent_id` response header is present but empty. The empty value was taken as a successful assignment, stored on the agent, and then failed with `IllegalStateException` inside the callback — where transport behavior is undefined — leaving an empty `agentId` that broke later RPCs far from the cause. An empty header now cancels the call exactly like a missing one
- Fix a connect timeout from Ktor's CIO engine being reported as `503 Service Unavailable` instead of `408 Request Timeout`. Its `ConnectTimeoutException` is a `java.net.ConnectException`, so it fell into the generic I/O-failure branch instead of the timeout check
- Fix a discovered path getting stuck when the proxy rejects its unregister. The agent removed a path locally only after the proxy confirmed the unregister, but the proxy rejects it when the path is gone or another agent now holds it, so the stale entry stayed forever, the reconcile retried and warned on every tick, and a changed URL was never applied. A rejection now removes the local entry, since the proxy no longer maps the path to this agent either way; transport failures still keep it for the next reconcile
- Fix `bin/docker-agent.sh` and `bin/docker-proxy.sh` running Docker with an empty image tag. They read the version from `build.gradle.kts`, but it now lives in `gradle.properties`; both scripts now read it from there, as the Makefile does, and stop with an error if it is missing
- Fix the proxy sending the agent scrape requests that Prometheus had already abandoned. When Prometheus timed out or disconnected, the proxy stopped tracking the request but left it queued for the agent, so the agent still scraped the target for nobody and a slow agent's backlog grew. The proxy now skips a queued request it no longer tracks
- Fix a path listed twice in an agent's config registering that agent twice. On a consolidated path the agent was appended again, so every scrape sent it two requests and Prometheus rejected the duplicate samples; on a non-consolidated path the agent displaced itself and incremented `proxy_agent_displacement_total`. A re-registration now replaces the agent's own entry and is not counted as a displacement
- Fix scrapes that Prometheus abandons leaving no trace. When Prometheus timed out and closed the connection, Ktor cancelled the request before the proxy recorded anything, so the most common real failure (a target slower than Prometheus's timeout but faster than the proxy's) was missing from `proxy_scrape_requests`, the latency histogram, `/debug`, and the dashboard. It is now recorded under the new outcome `client_cancelled`, with status 499 on `/debug` and the dashboard
- Fix a WARN with a full stack trace being logged for every scrape a client abandons. Ktor's `HttpRequestLifecycle` cancels a call when its client disconnects, as Prometheus does when a scrape outlives its timeout, and the proxy's catch-all `StatusPages` handler logged that `CancellationException` at WARN and tried to answer the closed connection. The cancellation is now logged at DEBUG, and the scrape is still recorded as `client_cancelled`
- Fix a WARN with a full stack trace being logged when a client disconnects while its response is being written. The failed write raises a `ChannelIOException` (a `ChannelWriteException` caused by the closed channel), which reached the proxy's catch-all `StatusPages` handler; like a cancelled call, it is now logged at DEBUG, as Ktor's own engine already treats it
- Fix an agent staying half-connected after one of its connection streams ended. A failed write stream closed the connection context and so ended the heartbeat, write, and scrape-processing tasks, but not the idle `readRequestsFromProxy` stream, which held the connection open until a scrape request arrived (and was lost) or the proxy evicted the agent. When any connection task ends, the others are now cancelled, so the agent reconnects at once
- Fix a host-only proxy address from `--proxy` or `PROXY_HOSTNAME` ignoring `agent.proxy.port`. Only endpoints read from the config file received the configured port, so a host-only value from the command line or environment dialed 50051. Every entry without a port now uses `agent.proxy.port`, and `AgentOptions.proxyHostname` reports each entry with its port

- Fix a scrape for an agent that had just disconnected being counted as `agent_backlog_full` instead of `agent_disconnected`. Each HTTP request failing to queue on the closed agent held a slot in the agent's backlog cap until its send failed, so when several arrived together one could find the cap reached with nothing queued and report a full backlog. Both answer 503, but `proxy_scrape_requests{type=...}` blamed a slow agent for a disconnect. A request over the cap now checks whether the agent has disconnected first. Found by the new Lincheck test (see Build & Tooling)
- Fix the agent leaking an HTTP client when a scrape is cancelled while the client cache is busy. A scrape releases its cached client in a `finally`, which runs in an already-cancelled coroutine when the scrape times out or its connection drops; if another scrape held the cache's lock at that moment, the release threw instead of waiting, so the client stayed marked in use and neither eviction nor shutdown ever closed it. The release now waits for the lock regardless of cancellation. Found by the new Lincheck test for the client cache (see Build & Tooling)

### Documentation

- Correct the CLI reference (`docs/cli-args.md` and the website's CLI Reference page) against the actual `@Parameter` definitions: remove the nonexistent `AGENT_MAX_CONTENT_LENGTH_MBYTES` environment variable (`--max_content_length_mbytes` has none); add the missing `--agent_token`, `--dashboard` / `--dashboard_port` / `--dashboard_path`, and `--https_truststore` / `--https_truststore_password` flags and the `--conf`, `--tf-disabled`, and `--ref-disabled` aliases; correct the `--gzip` default (`512`, not `1024`) and the `--proxy` default (`localhost`) and document its comma-separated failover list; and drop the removed `all` log level
- Move `DESIGN.md` and `PRODUCT.md` from the repository root to `docs/` (together, since the design tooling resolves both from one directory), and move `prom-agent.conf` to `examples/`, dropping a stale `test_val` path that scraped the removed `/__test__` endpoint and a developer-specific `proxy.hostname`. The Example Configs page gains a section for it
- Bring `docs/TESTING.md` and `docs/KDOC_SUMMARY.md` in line with the build. `docs/TESTING.md` now names every spec -- its inventory had missed thirty -- with a per-directory tree in place of its per-file one, uses `koverHtmlReport` rather than the nonexistent `koverMergedHtmlReport`, documents the `koverVerify` and `koverVerifyPerClass` gates, lists the harness config helpers under `harness/` where they live, matches its coverage exclusions to `configureCoverage()`, and replaces its JUnit example with a Kotest `StringSpec` one. `docs/KDOC_SUMMARY.md` names `make kdocs` (not `make dokka`), Dokka 2.2.0 (not 2.1.0), and `public`-only visibility in the generated site, counts ten proxy-side classes, and drops a broken link and stale file counts. Finding references name their review
- Correct other documentation that had drifted: the agent configuration page said a retryable rejected discovered path is retried every poll, where it now backs off; the release skill named `make check-gpg-env` (the target is `_check-gpg-env`); `llms.txt` cited the shadow version of an old finding as current; and the README's Kotlin badge said 2.4.0
- Add the September 2026 code review (`docs/archive/CODE_REVIEW_SEPTEMBER_2026.md`, archived once all 34 of its findings were resolved), whose findings the security and failover changes above address
- Add the late September 2026 code review (`docs/archive/CODE_REVIEW_LATE_SEPTEMBER_2026.md`, archived once all 31 of its findings were resolved), whose findings the agent reliability, scrape outcome, metrics, redirect, label, path-limit, and test-infrastructure changes above address
- Move point-in-time documents into `docs/archive/`: the June and July 2026 code reviews, the July 2026 feature proposals, and the design specs and plans under `superpowers/`, with references in `docs/TESTING.md` now naming the archived files. Stop tracking the IntelliJ files that `.gitignore` already listed (`misc.xml`, `kotlinc.xml`, `inspectionProfiles/Project_Default.xml`) and personal plugin state (Copilot, Sweep, Material Theme, PHP), which is now ignored
- Add the agent's `agent_filter_lines_dropped` and `agent_filter_bytes_saved` counters to `docs/metrics-and-grafana.md`, which the website's monitoring page already listed
- Label the TLS example configs (`examples/tls-no-mutual-auth.conf`, `examples/tls-with-mutual-auth.conf`) as using committed test certificates whose private keys are public, remove `enableTrustAllX509Certificates` from the no-mutual-auth example, and correct its mutual-auth sibling's comment about which client files are required
- Bring the proxy failover descriptions in the README, `llms.txt`, `CLAUDE.md`, and the website's production and agent configuration pages in line with the 4.1.0 rule (a rejected registration fails forward; only a registered connection that drops fails back), add the 4.1.0 features to `llms.txt`, and explain in `docs/TESTING.md` why the Lincheck specs must not use MockK, whose inline mocking made later specs in the same JVM fail with Lincheck's `Non-determinism found`
- Document the rest of 4.1.0 on the website: the security page now covers isolation between agents (scrape results only from the owning agent, heartbeats bound to their connection, calls bound to an identity with the transport filter disabled, and that binding's limit), the takeover rule for non-consolidated paths, credential redaction in URLs, and the scrape port's content-type and security headers; the proxy configuration page says to give each agent its own identity behind a reverse proxy; the TLS page notes the move to BoringSSL; and the embedded-agent page lists what changed for embedders

### Build & Tooling

- `koverVerify` now enforces coverage floors (line 95%, branch 87%), and CI runs it explicitly beside the test suite. It is deliberately not wired into `check`: it cannot tell a coverage regression from a run with no tests, so it would fail `build -x test`
- The container suite's proxy and agent images now build under stable tags with `deleteOnExit = false`, so a clean run no longer strands a dangling ~591MB image per image built, and an unchanged jar reuses the cached image. Container ports now publish on `127.0.0.1` through a Testcontainers `CreateContainerCmdModifier` hook, so a foreign loopback listener can no longer answer requests meant for a container
- Add `make docker-clean` and `make docker-clean-dry` (`bin/docker-clean-tests.sh`) to reclaim Docker disk left by the container tests. The script matches only Testcontainers-labeled containers and networks, `localhost/testcontainers/` images, and — under `--built`, which `--all` includes — the suite's own `prometheus-proxy-test/` images, and it prunes dangling images only; it never runs an unfiltered prune
- Generate the dashboard's htmx WebJar versions into `BuildConfig` (`HTMX_VERSION`, `HTMX_WS_VERSION`) from `libs.versions.toml`. The served asset path embeds the WebJar version, and with hand-maintained constants any htmx bump would have silently turned `/dashboard/assets/htmx.min.js` into a 404. htmx stays pinned to 2.x — htmx 4 removes the WebSocket events the dashboard's connection indicator relies on — and the catalog now documents why
- Normalize line endings in `.gitattributes` (LF for text regardless of `core.autocrlf`, with explicit LF for shell scripts and CRLF for batch files, and `.editorconfig` matching), store `gradlew.bat` normalized (LF in the repository, CRLF on checkout), and mark `ConfigVals.java` and `website/uv.lock` as `linguist-generated`. The Makefile now routes every Gradle invocation through one `$(GRADLE)` variable
- Expand test coverage (line 96.5% → 97.4%, branch 87.2% → 90.4%) with specs for the embedded-agent API, transport-filter-disabled mode, both stale-agent cleanup branches, the backlog health checks, heartbeat-driven eviction, and container port binding; the transport-filter and dashboard-link fixes above, and the container port-binding fix, came out of this work. Shared test helpers replace setup that five spec files duplicated
- Fail a harness spec's setup at once when its agent does not connect, or does not register its initial paths, within the startup timeout, and stop whatever it started -- also when a setup step throws -- so the next spec's ports are free. `HarnessSetup` ignored the result of both waits, so a TLS or auth misconfiguration surfaced after a silent 10-second wait as every test in the spec failing on a symptom, such as a blank `agentId`
- Run `TlsNoMutualAuthTest` and `TlsWithMutualAuthTest` over Netty, on their own `TestPorts` gRPC ports. They ran in-process, where grpc-utils builds a plaintext channel and ignores TLS, so they still passed with the agent's trust store and client certificate removed, and only `ContainersTlsTest` -- which does not run on pull requests -- completed a real TLS handshake. Both now put every call in the standard harness suite through a TLS (or mutual-TLS) channel on every build
- Remove the unused `org.eclipse.jetty:jetty-servlet` 11.0.26 dependency. Nothing referenced it -- the admin and metrics servers run on Jetty 12 from common-utils -- but its Jetty 11 servlet classes, a line that no longer gets community security releases, shipped in both fat JARs, where dependency scanners flag them
- Rename the proxy and agent Dockerfiles from `etc/docker/{agent,proxy}.df` to `etc/docker/{agent,proxy}.Dockerfile`, so Dependabot recognizes them and now bumps their digest-pinned `eclipse-temurin:25-jre` base, which was updated by hand; a major version (another Java line) stays a deliberate change. `make docker-push`, the container tests, and the docs use the new names
- Pin `mkdocs-material` (9.7.7) in `website/pyproject.toml`, so `website/uv.lock` holds it for both `make site` and the docs workflow, which dropped their `--with mkdocs-material` flags; `make site` resolved the latest version while CI pinned 9.7.7. Dependabot now also updates the docs site's `uv` lock and the nginx example's base image
- Tidy the build scripts: `make build`, `make tibuild`, and `make jars` no longer run `generateProto` themselves (the protobuf plugin runs it before compiling), `testing/start-prometheus.sh` quotes its mount path and pins `prom/prometheus:v3.14.0`, and `website/pyproject.toml` drops its placeholder description and a nonexistent readme
- Make several tests check what their names say. `AgentBacklogDriftTest` re-implemented the backlog bookkeeping of `AgentGrpcService.readRequestsFromProxy` in its own body and asserted that copy, so deleting the production `catch` still passed; it now drives the real method on a real `Agent` with only the gRPC stub replaced, and fails if the backlog slot of a request that can't be forwarded isn't given back. `AgentContext` takes an injectable clock (defaulting to the monotonic one), so its activity-time tests assert exact durations on a test clock instead of sleeping and checking that a value changed, and `lastRequestDuration` is readable, so the "request time" tests finally check it. Also: the HTTP-client-cache close test asserts the cache refuses new clients, the `equals` test compares two contexts with the same id, and the retry-loop test counts register calls instead of loop checks
- Stop test resources outliving a failed test. `proxyCallTest` stopped its HTTP servers only after its last assertion, so any failure or timeout left them bound for the rest of the JVM; they now stop in a `finally`. `AgentTest` releases the gRPC channel and HTTP client cache of every agent it builds, which about 40 tests never did
- Give every port a test binds a checked entry in `TestPorts`, clear of the ports real services use. `TestUtils.startProxy` and `startAgent` bound the product defaults -- the proxy's gRPC port (50051) and, when a spec enabled them, the admin and metrics servers (8092, 8082, 8093, 8083) -- so any local process holding one failed the specs that start a proxy; they now bind dedicated `TestPorts` entries unless a spec passes its own, which `HarnessHelpersTest` checks. The four ports that were literals outside `TestPorts` -- `timeoutTest`'s target (9900, bound by every standard harness suite) and three standalone specs' -- moved in as 9525–9528. The eight harness gRPC ports in the OS's ephemeral range (50440–50441 and 50460–50465), where another test's outgoing connection could hold one just as a spec bound it and CI twice failed with `BindException: Address already in use`, moved to 9517–9524. `TestPortsTest` fails on a duplicate port and on any port of 32768 or above, except the product default gRPC port, which is only asserted and used inside containers. `awaitPortReady` now fails when a server never answers instead of warning and letting the test fail later on a refused scrape, and the dashboard spec's "unserved" target URL names an `.invalid` host instead of another spec's dashboard port
- Make the test suite less timing-dependent and cover discovery and chunk-failure paths it missed. `HttpClientCache` takes an injectable `TimeSource`, so its expiry tests advance a test clock, and wait for the sweeper with `eventually`, instead of sleeping against real timeouts; the cleanup-service tests wait for a sweep to have actually run instead of sleeping and then asserting that nothing happened; discovery's `run()` loop and per-path failure isolation are now tested; and the chunk-failure tests assert the exact counter and stage label. The harness helpers fail fast: a port still in use throws, and a missing test config is no longer fetched from GitHub `master`
- Harden the GitHub Actions workflows: every action is pinned to a commit SHA, with its version in a trailing comment, including the ones that receive secrets (`anthropics/claude-code-action`, `codecov/codecov-action`); `claude.yml` moves from `actions/checkout` v4 to v5 like the other workflows; `ci.yml` cancels a superseded pull-request run, while runs on `master` are never cancelled; `ci.yml` no longer runs lint and detekt a second time after `build -x test`, which already runs them; and a new `.github/dependabot.yml` keeps the actions and the Gradle version catalog current with weekly grouped updates
- Run `container-tests.yml` only on a push to `master` and on demand (`workflow_dispatch`), no longer on pull requests; its path filter and concurrency group, which only served pull-request runs, are removed. `ci.yml` still runs on every pull request, and on `master`, where `build` stays a required status check, and gains `workflow_dispatch`
- Run the test suite on Java 25, the runtime the Docker images ship, while main code still compiles for Java 17: the `Test` tasks use a Java 25 toolchain launcher (`testJvm` in `libs.versions.toml`), and CI installs JDK 25 alongside the JDK 17 compile toolchain. Bump `protoc` and `protobuf-kotlin` from 3.25.3 to 3.25.9, the protobuf-java version grpc 1.84.0 depends on, and `netty-tcnative-boringssl-static` from 2.0.75.Final to 2.0.81.Final, the version grpc 1.84.0 is tested with, and keep Dependabot from proposing protobuf majors, which grpc does not support, or htmx majors, which change the API the dashboard is built on, or any netty-tcnative update, which follows grpc. Pin the container tests' nginx stubs to `nginx:1.29-alpine` instead of the floating `nginx:alpine`, and their Prometheus to `prom/prometheus:v3.14.0` instead of `latest`
- Clear the build's Gradle 10 deprecation: the `taskinfo` plugin, whose call to `Project.getProperties` raised it, now loads only when a `ti*` task is requested (as `make tibuild` does). Also remove the unused `kotlin("test")` test dependency, a redundant `compileKotlin` dependency on `generateProto` (the protobuf plugin already runs it first), and a duplicate coverage exclusion, and read the build's environment variables through Gradle providers
- Add a per-class line coverage floor. The total floors left a few points of headroom that a new, untested class could hide in; a `perClass` Kover report variant now requires every hand-written class to reach 80% line coverage on its own. Compiler-generated lambda classes, whose lines still count toward the totals, and the `Proxy`/`Agent` JVM entry points are excluded. It runs as its own Gradle invocation (`koverVerifyPerClass`, a separate CI step and a second `make coverage-verify` command) because Kover 0.9.9 applies one report variant's filters to every Kover report built in the same run, which corrupts the total report; the build fails fast if both are requested together
- Trim `CLAUDE.md` and move its dashboard and shadow-JAR constraint sections to path-scoped files under `.claude/rules/`
- Build the documentation site in CI from `website/uv.lock` with `uv run --locked`, the same resolution `make site` uses, instead of a separately pinned Zensical 0.0.45 on an unpinned Python, so the deployed site now builds with the locked Zensical (0.0.63) on Python 3.14. The docs workflow also drops its trigger on a nonexistent `main` branch and scopes the Pages write and OIDC permissions to the deploy job
- Make `.dockerignore` an allowlist of the two fat JARs the images copy. BuildKit, which `docker build` and `make docker-push` use, already transferred only the files a `COPY` names, so builds there are unchanged; the legacy builder sent the whole repository, including `build/` (about 137 MB). The proxy image now exposes the dashboard's default port 8094 instead of 50440, which belongs to the nginx example, and both images create their user and `/app` in one layer
- Rewrite `etc/compose/proxy.yml` as a current Compose file. It used the retired Docker Cloud stack format, which `docker compose` cannot run, fetched its proxy config from a personal repository, and ran a separate test Prometheus image; it now runs a proxy, an agent, and Prometheus, configured by `etc/compose/agent.conf` and `etc/compose/prometheus.yml`. The website's Compose example drops the obsolete `version` key, and `nginx/docker/run.sh` gains a shebang, runs from its own directory, and builds a descriptively named image
- Remove `grpc-netty-shaded`. The proxy and agent build their gRPC servers, channels, and TLS contexts with the unshaded `grpc-netty` transport that common-utils' `grpc-utils` brings, so the shaded copy, and the native libraries bundled for its shaded classes, were never used; dropping it removes about 10 MB from each fat JAR, and the pinned `io.grpc.NameResolverProvider` service file now names the unshaded Unix-domain-socket resolver. The fat JARs' TLS provider changes with the common-utils 4.1.0 update instead; see Behavior Changes. An application that embeds the agent and relied on `grpc-netty-shaded` arriving through it must now declare that dependency itself
- Add `ShadowServiceFilesTest`, which checks that every class listed in the pinned fat-JAR service files loads and implements its service. Only the container suite runs the fat JARs, so the default tests never read those files: a stale entry, such as the shaded `UdsNameResolverProvider` left behind after removing `grpc-netty-shaded`, passes the default suite, then makes gRPC throw `ServiceConfigurationError` and the agent fail at startup
- Add a shared `captureLogs<T>(level) { … }` test helper (`src/test/kotlin/io/prometheus/common/LogCapture.kt`) that attaches a logback `ListAppender` to a class's logger and restores the appender and level afterward, replacing nine hand-written copies across five specs

- Add formal checks of the concurrency the unit tests exercise only by example, as Lincheck specs (Lincheck 3.7, a new test dependency) that race each class's operations across threads and check its invariants after every run. `AgentContextLincheckTest` covers the proxy's scrape-request hand-off (`writeScrapeRequest`, `readScrapeRequest`, `invalidate`): each write's outcome must fit a sequential order and no accepted request may be stranded; it found the `agent_backlog_full` mislabel above. `ScrapeRequestManagerLincheckTest` covers in-flight tracking: the in-flight limit holds, each request keeps one completer's result, and a disconnect fails only its own agent's requests. `AgentConnectionContextLincheckTest` covers the agent's scrape-request backlog count across `close()`, `HttpClientCacheLincheckTest` the client cache's eviction, expiry, and `close()` racing scrapes, checking that no client in use is closed and none leaks; it led to the client leak above. `ProxyPathManagerLincheckTest` races path registration, unregistration, and agent removal on the real code the TLA+ `ProxyRegistry` spec models, checking the same invariants: no path left on a removed agent, path counts matching the path map, and identities and consolidation modes kept apart. `AgentPathManagerLincheckTest` races the agent's static registration, unregistration, and discovery reconciles over a real in-process gRPC connection and checks that the agent's local path map and the proxy's registrations agree, and `ProxyMetricsLincheckTest` checks that no per-path histogram series outlives its path's removal. The specs carry a new Kotest `Lincheck` tag, which the `Test` task's default `kotest.tags` expression (`!Lincheck`) leaves out of `./gradlew test` and CI, since together they take several minutes; `make lincheck-tests` runs them
- Add TLA+ specs under `specs/tla/`. `ProxyRegistry.tla` models the proxy's agent registry, path map, and scrape lifecycle, and checks that no path is left on a dead agent, that `pathCounts` matches the path map, that identities and consolidation modes stay apart, that only the owning agent can answer a scrape, and that every scrape finishes even with the handler timeout off. `AgentFailover.tla` models the agent's endpoint failover and checks that it settles on a working proxy, fails back after a registered connection drops, and fails forward otherwise; with the 4.0.0 fail-back rule it reproduces that release's retry loop. `make tla-checks` downloads the TLA+ tools (pinned by `TLA_VERSION`, git-ignored) and runs both quick models in about 15 seconds
- Add `make xxl-tests`, which reruns the full check with the XXLARGE harness profile, as `make mini-tests` does with MINI

### Dependencies

- Update dependencies: Kotlin 2.4.10 → 2.4.20, gRPC 1.83.1 → 1.84.0, Logback 1.6.1 → 1.6.3, SLF4J 2.0.18 → 2.0.20, Dropwizard metrics 4.2.39 → 4.2.40, Ktor 3.5.2 → 3.6.0, common-utils 3.2.2 → 4.1.0, protobuf-java (`protoc` and `protobuf-kotlin`) 3.25.3 → 3.25.9, and netty-tcnative-boringssl-static 2.0.75.Final → 2.0.81.Final, the versions grpc 1.84.0 builds and tests with. The capped read of a scrape response moves from `readRemaining(max)`, which Ktor 3.6 deprecates, to `readBuffer(max)`, which it delegates to, and `EMPTY_BYTE_ARRAY` is now defined in `Utils` rather than imported from common-utils
- Update build and test tooling: Gradle wrapper 9.6.1 → 9.7.1, detekt 2.0.0-alpha.5 → 2.0.0-alpha.6, Kotest 6.2.3 → 6.2.5, the Gradle versions plugin 0.57.0 → 0.64.0, the BuildConfig plugin 6.0.10 → 6.1.1, and the `pambrose-gradle-plugins` convention plugins 1.1.1 → 1.1.5
- Update the documentation site's Python dependency lock (`website/uv.lock`): Zensical 0.0.52 → 0.0.63, which drops the `colorama` transitive dependency, plus click, deepmerge, pygments, and pymdown-extensions (11.0.1 → 12.0.1); the built site's page content is unchanged. `mkdocs-material` moves 9.7.6 → 9.7.7 and is now pinned in `website/pyproject.toml` and held in the lock (see Build & Tooling)

### Internal

- Validate the settings that must be positive -- the agent's internal, discovery, chunk-size, and HTTP-client values, and the proxy's internal timeouts and in-flight scrape limit -- through one `requirePositive` helper, and the gRPC timeout and keepalive settings, which also accept the -1 default sentinel, through `requireGrpcTimeout` beside it -- which replaces a private `ProxyOptions` helper and two inline copies in `BaseOptions`. Each still logs under its own options class, an invalid value's error now always includes the value, and the dashboard's `maxSessions` is now logged at startup. Drop an `OptionsTest` case that repeated `ConfigValsTest`'s agent-internal defaults, without the retry settings
- Clear the compiler warnings from the scrape-limit and dashboard-session counters: the unused-return-value checker flagged `decrementAndFetch()` / `incrementAndFetch()` calls made only for their side effect, which now use the `-=` / `+=` atomic operators, and a deliberate `== null` comparison in `AgentContextTest` now suppresses `SENSELESS_COMPARISON`
- Skip the per-scrape `/debug` and dashboard bookkeeping when neither is on. For every agent on every scrape the proxy built a status string, formatted the time, took two process-wide locks, and emitted a `ScrapeCompleted` event, although debug and the dashboard both default to off; the activity line is now written only when debug is enabled, and the scrape record and event only when the dashboard is
- Simplify string handling in `Utils` (`sanitizeUrl`, `redactQueryValues`, `parseHostPort`) with `substringBefore` / `substringAfter`, and compile the userinfo-redaction regex once instead of on every scrape request. No behavior change

## [4.0.1] - 2026-07-31

### Bug Fixes

- **The dashboard's path layout now identifies agents by name rather than internal id.** `PathView` carried only `agentId`, so the path table showed `1` where the agent list showed the agent's name. The two layouts are meant to be read against each other — find a failing path in one, look that agent up in the other — so an internal id in one view forced a manual translation, and on a proxy with forty agents an impractical one. `ScrapeRecord` and `PathView` now carry `agentName`, and both layouts share one `agentLabel()` helper so an agent that has not finished registering never appears under two different labels. Ids are still used for grouping; only the displayed value changed
- **Fixed 29 WCAG AA contrast failures in the dashboard; the measured floor is now 4.59:1.** Three tokens were a step too light — `ink-3` (`#78828f` light / `#6f7986` dark), `ok` (`#1f8a4c`) and `warn` (`#a8710a`), the last failing in a state no test fixture had ever rendered. Every failure had the same cause: the colors were tuned against `--surface`, but each also lands on `--surface-2`, a full tonal step tighter, under every table and section header. Contrast was measured from real renders in headless Chrome across both themes, both layouts, and 1280px/390px viewports rather than computed by hand
- **The dashboard was unusable with a screen reader.** Added the `lang` attribute, a `main` landmark, `scope` on the path table's column headers, and a table caption. Connection loss and recovery are now announced through a polite live region — the beacon reported that state with colour and a change of rhythm, neither of which reaches a screen reader, so the page could go silently stale while still appearing live. The live region is deliberately placed outside every out-of-band region: one the push loop rewrote would re-announce itself on every frame
- **Fixed a latent 4px page scroll in the dashboard.** The main area sized itself with `calc(100vh - 44px)` against a status bar that actually measures 48px; it now uses column flex and derives the height instead of hard-coding it
- Dashboard nav links now reach a 44px touch target under `pointer: coarse` only, since target size follows the input device rather than the viewport; status-bar stats no longer wrap mid-phrase at 390px; and a departed count explains why the paths counter can read `0` above three visible rows

### Documentation

- Add `PRODUCT.md` (product truth) and `DESIGN.md` plus its `.impeccable/design.json` sidecar (the dashboard's visual system: color tokens, typography roles, component inventory, and the named rules behind them). `DESIGN.md` records the measured contrast floor so a future color change can be checked against it
- Fix Markdown link formatting in the documentation-links section of `README.md`

### Internal

- Replace the last `java.util.concurrent.atomic` holdout in the codebase with `kotlin.concurrent.atomics.AtomicBoolean` in `MetricFilter`, matching the named-argument `compareAndSet` idiom used elsewhere. No behavior change
- Update dependencies: gRPC 1.83.0 → 1.83.1, Ktor 3.5.1 → 3.5.2, Logback 1.6.0 → 1.6.1, common-utils 3.2.1 → 3.2.2, and the `pambrose-gradle-plugins` convention plugins 1.1.0 → 1.1.1
- Move the Gradle versions plugin to its new coordinate (`com.github.ben-manes.versions` → `io.github.ben-manes.versions`) and update it 0.54.0 → 0.57.0
- Update the documentation site's Python dependency lock (`website/uv.lock`): Zensical 0.0.51 → 0.0.52 and Markdown 3.10.2 → 3.10.3

## [4.0.0] - 2026-07-25

### Bug Fixes

- Redirect the operational dashboard's root (`/`) to the configured base path (default `/dashboard`) instead of returning a 404, so typing just the host and port reaches the dashboard. Skipped when the dashboard is already served at `/`.
- Fix the operational dashboard's per-agent URL not being reloadable. Selecting an agent pushes `/dashboard/agents/{id}` into the address bar (so a view is bookmarkable and shareable), but reloading or opening that URL returned only the bare detail fragment — the agent's text with no dashboard around it. The route now distinguishes an htmx row-click swap from a full navigation by the `HX-Request` header: the swap still gets just the detail pane, while a reload, bookmark, or shared link gets the whole dashboard with that agent selected. History-restore requests, which also carry `HX-Request`, are served the full page too
- Fix the operational dashboard never applying its live updates in the browser. The WebSocket push wrapped its out-of-band regions in a container `<div>`; the htmx WebSocket extension iterates only the *immediate* children of a message, so the wrapper was the sole element it processed — it had no id to match, and every region nested inside it was silently discarded. An agent connecting, a path registering, or the status counters changing therefore appeared only after a manual reload. The regions are now emitted as top-level siblings. The harness test that "covered" this only inspected the raw frame text, so it passed while the swap was broken; a unit test now asserts the regions are top-level, and the browser behaviour is verified end-to-end. The row-click detail fetch had the same wrapper, which nested a duplicate `#detail` id; it now returns the element itself and swaps it with `outerHTML`
- Fix the `hostName` service-discovery label, which reported the **proxy's** hostname instead of the agent's. The label is documented as "hostnames of agents serving this path" and is a reserved key the proxy computes itself (agents cannot override it), but the agent was sending the proxy endpoint it had dialed — so every discovered target carried the same value and the label identified nothing. It now reports the agent's own host. **This changes an existing target label value**: on upgrade Prometheus sees the new label and starts fresh series for affected targets, a one-time churn. The alternative was worse once proxy failover landed, since a value tracking the current endpoint would change on every failover and churn the series repeatedly

### New Features

- Add an optional read-only **operational dashboard** on the proxy, answering "why isn't this target scraping?" without log-diving. Enable with `--dashboard` / `DASHBOARD_ENABLED` / `proxy.dashboard.enabled`; it listens on its own port (`--dashboard_port`, default `8094`) and is **off by default**, matching the admin and metrics posture. The layout is master-detail: connected agents on the left, and for the selected agent its identity, registered paths, backlog, eviction countdown, and its own recent scrape results on the right
- The dashboard is server-rendered with the Ktor HTML DSL and updates live over a WebSocket, pushing HTML fragments rather than JSON so there is no client-side templating. Interaction is [htmx](https://htmx.org), which ships as a WebJar dependency served from the classpath — there is no CDN and no committed third-party JavaScript, so the dashboard works in the airgapped environments this product is frequently deployed into
- The dashboard is deliberately **not** on the admin port. That port is a Jetty servlet container whose only extension point is a path-to-servlet map, so Ktor routing and WebSockets cannot attach to it. A separate port is also the better posture: Kubernetes probes target `/ping` and `/healthcheck` on the admin port, so a shared port could not be firewalled without taking the probes down with it. The dashboard has **no authentication and no TLS** — like the admin and metrics ports — and must not be exposed publicly
- Add a `ProxyEvent` bus (`MutableSharedFlow`) so proxy topology changes are observable rather than only pollable. Agent connect/register/disconnect and path register/unregister emit events; emission is non-blocking (`tryEmit` with `DROP_OLDEST`) so it is safe on gRPC transport threads and inside the path-map monitor, and can never stall a registration. Values that drift rather than change — backlog depth, map sizes, eviction countdowns — are sampled on a ~2s timer instead, since they have no discrete moment to emit from
- Add a second, **path-centric layout** to the dashboard at `/dashboard/paths`, switchable from a link in the top bar. One flat row per path — target URL, serving agent, source, and the last scrape's status and duration — organized the way a Prometheus alert arrives rather than the way the proxy stores state. Both layouts are plain URLs, so either is bookmarkable, and the layout a session is viewing is carried over the WebSocket so a push only ever contains the regions that exist on that page
- A path whose agent has disconnected **stays visible** in the path layout, marked `gone` and still naming the agent that was serving it. Previously such a path vanished entirely: the proxy deletes a path the instant its last agent departs, and the agent-centric layout filters by agent, so a target that *stopped* working disappeared at exactly the moment an operator went looking for it. Those rows are reconstructed from recent scrape history, which outlives the agent and is bounded by `proxy.dashboard.recentScrapesQueueSize` (default 200), so this is a recent-past view rather than an audit log
- Extend `RegisterPathRequest` with `target_url` and `path_source`, so the proxy learns which endpoint an agent actually scrapes for a path and whether the registration came from static config or dynamic discovery. Both were previously agent-only facts, which is why the dashboard could not show them. The fields are additive and optional: an agent predating them leaves both unset and the dashboard renders a dash. On a **consolidated** path the values reported are the first registrant's, matching how path labels have always behaved
- The dashboard's **live** indicator now reflects the WebSocket connection's real state. htmx's WebSocket extension already reconnects with backoff after the proxy restarts or the link drops (every server-side close arrives as an abnormal closure, which is exactly the case it retries); the indicator now turns red and reads *reconnecting…* for the duration and reverts to green on reconnect, so a frozen page can no longer keep claiming it is live. The reconnect interval is also capped at ~2s (htmx's default backoff doubles to 64s and only resets on success, which for an internal dashboard left the page dark for tens of seconds after the proxy was already back)

- Add agent-side proxy failover, so redundant proxies can be run without DNS tricks or a TCP load balancer. The agent takes an **ordered** list of proxy endpoints and connects to the first that answers: `agent.proxy.endpoints = [ "proxy-a:50051", "proxy-b:50051" ]`, or the same list comma-separated in `--proxy` / `PROXY_HOSTNAME`. A single value resolves to a one-element list and behaves exactly as before, so existing configurations are unaffected. `endpoints` is the base when non-empty and `agent.proxy.hostname` is used otherwise; env and CLI each replace the list wholesale rather than merging, and `agent.proxy.port` supplies the default port for config entries that omit one. An unparseable endpoint fails at agent startup rather than surfacing later as a connection error
- Failover semantics: a **failed connect** advances to the next endpoint, wrapping at the end, while a connection that came up and then **dropped** returns to the head of the list. The list is therefore a priority order rather than a ring — a recovered primary is picked up on the next reconnect with no health prober, timer, or manual step. Only one connection is active at a time, and the agent registers its paths on whichever proxy it is connected to, so a standby serves nothing until an agent fails over to it. Rotation reuses the existing `reconnectPauseSecs` pacing; there is no separate failover pause
- Scrape an HA pair with Prometheus `static_config`, **not** `http_sd_config`: a standby proxy returns an empty service-discovery list, which Prometheus treats as target *deletion* rather than as a failed scrape — the series would silently vanish with no `up=0` and no alert. With `static_config` the standby returns `404` for a path it does not know and records `up=0` as expected
- All failover endpoints share one TLS context and one authority override, so endpoints with different CAs or certificate SANs fail with an opaque handshake error rather than a clear configuration error. Simultaneous multi-homing (registering on several proxies at once) and proxy clustering remain out of scope
- Add optional per-path metric filtering at the agent, so unwanted metric families are dropped *before* the payload crosses the network boundary. Configured as a top-level `agent.filters` list keyed by path — each element takes `path`, `metricNameAllow`, and `metricNameDeny` (all three required; write `metricNameAllow: []` for a deny-only filter). The default is `filters: []`, so an existing config with no `filters` key loads unchanged and nothing filters unless asked. Regexes are **fully anchored** (`Regex.matches()`), matching Prometheus `relabel_config` / `metric_relabel_configs` semantics — `"go_"` matches nothing, `"go_.*"` is required to match `go_goroutines` — and `metricNameDeny` is applied after `metricNameAllow`, so deny wins on overlap. `filters` is a list, so it is config-file only with no CLI/env equivalent; an invalid regex fails agent startup rather than surfacing later on a scrape
- Filtering matches per **metric family**, not per series: a `# HELP`, `# TYPE`, or (OpenMetrics) `# UNIT` line opens a family, the allow/deny verdict is computed once against the family name, and every sample line belonging to it — the exact name, or the name plus a recognized suffix (`_bucket`, `_sum`, `_count`, `_created`, `_total`, `_gsum`, `_gcount`, `_info`) — inherits that verdict. A histogram's `_bucket` / `_sum` / `_count` series are therefore always kept or dropped together with their metadata lines, so a filter can never deliver a histogram missing some of its series. A sample line with no open family (a payload carrying no `TYPE` lines) is judged literally on its own full name. One consequence worth knowing: once a family is open, a series-level rule such as `metricNameDeny: [ "http_req_duration_seconds_bucket" ]` is a silent no-op, since the bucket lines inherit the family's verdict rather than being matched themselves
- Filtering runs between the scrape and the gzip decision, so gzip (`minGzipSizeBytes`) and chunking (`chunkContentSizeKbs`) both see the already-reduced payload and the bandwidth saving composes with them. `maxContentLengthMBytes` is the deliberate exception — it still guards the **raw** response, so filtering can never be used to slip a payload past that memory bound
- Filtering **fails open**: a non-text `Content-Type` (protobuf, an HTML error body) or a body that is not valid UTF-8 passes through unfiltered and byte-exact rather than risk corrupting it, each logging a warning once per path. The worst case is bandwidth not saved, never a corrupted payload
- Filters are matched by path regardless of how the path was registered, so they cover both static `agent.pathConfigs` entries and paths added at runtime by dynamic target discovery
- Add two agent counters, `agent_filter_lines_dropped` and `agent_filter_bytes_saved`, both labeled by `launch_id` and `path`, so operators can see what each filter is actually removing. Series are only created for paths that have a filter configured, so cardinality is bounded by the number of filters rather than the number of registered paths

- Add **per-agent identities with path authorization**. A single shared `agentToken` cannot tell agents apart, so any holder could register any path — including one already served by another agent — silently taking over its metrics (the high-severity finding of the June 2026 security review). `proxy.auth` is a list of named identities, each with its own token and allowed path glob patterns (`*` matches a run of characters, `?` exactly one; an empty `paths` list allows all): the proxy resolves the presented token to an identity (constant-time SHA-256 digest compare) and rejects a `registerPath` outside the identity's patterns with a "not authorized" failure reason, which the agent surfaces as `RequestFailureException`. An unknown token still closes the call with `UNAUTHENTICATED`. No agent-side change is needed — agents present an identity token exactly as they presented the shared one
- Per-agent auth is **additive and non-breaking**: it activates only when `proxy.auth` is non-empty, and a legacy `proxy.agentToken` set alongside it is honored as an extra allow-all identity (with a startup warning) so agents can be migrated one at a time. `proxy.auth` is config-file-only (a list of objects cannot be expressed via CLI/env/`-D`); identity names must be unique and tokens non-empty, validated fail-fast at startup. The resolved identity travels from the auth interceptor to the handler via a gRPC `Context` key rather than being stored on `AgentContext`
- Agent-facing RPCs now **bind the caller-supplied `agentId` to the connection** that presented it. agentIds are sequential and echoed back in a response header, so an authenticated agent could otherwise pass a neighbor's agentId with its own valid token — registering paths against the victim's context, unregistering the victim's paths, or draining its scrape queue. `unregisterPath`, previously ungated, is covered by the same check

- Add **dynamic target discovery** on the agent: an opt-in reconcile loop (`agent.discovery`) that keeps registered paths in sync with a watched HOCON/JSON file, so targets can be added, removed, or re-pointed at runtime without an agent restart — and without interrupting the paths that did not change. The file holds a `paths` list of the same `{ name, path, url, labels }` shape as `pathConfigs` (`path`/`url` required, `name` defaults to `path`, `labels` to `"{}"`); every `reconcileIntervalSecs` (default 30) the agent registers newly-listed paths, unregisters removed ones, and re-registers a path whose `url` or `labels` changed. Off by default; enabling it with an empty `file.path` or a non-positive interval fails fast at startup
- Discovery is **additive with static config, and static wins**: `pathConfigs` entries are a baseline the reconciler never adds, updates, or removes, and a discovered path colliding with a static one is skipped with a warning. Each registered path carries a `PathSource` (`STATIC` / `DISCOVERED`), sent to the proxy in `RegisterPathRequest.path_source` and shown on the dashboard as `cfg` / `disc`. Leaving `pathConfigs` empty gives discovery-only operation
- Discovery reads are **fail-safe**: a missing, unreadable, or malformed file throws inside the tick, which is logged and skipped, leaving the live (last-known-good) set untouched — only a *successfully parsed* file reconciles, so a valid-but-empty `paths = []` removes all discovered paths while a transient bad write removes nothing. Duplicate paths within the file resolve last-entry-wins (logged); a registration the proxy rejects is logged, skipped, and retried on the next tick without aborting the rest of the reconcile. The whole diff-and-apply runs under the agent's path mutex, atomic with respect to concurrent register/unregister/clear
- Discovery **polls** rather than watching the filesystem, because the environments it targets (Kubernetes `ConfigMap` symlink swaps, bind mounts) do not deliver reliable file-change events; the interval doubles as a periodic full resync. The source is a `fun interface` (`PathDiscoverySource`), so Kubernetes/Docker sources can be added later without touching the reconciler; the file source ships as `FileDiscoverySource`, and an annotated example lives at `examples/discovery-targets.conf`

### Behavior Changes

- **`proxy_scrape_requests{type}` and the latency histogram's `outcome` label gained `upstream_timed_out`.** An agent-reported scrape timeout (408/504 — the agent answered promptly to say its *own* fetch of the target exceeded `agent.scrapeTimeoutSecs`) was previously labeled `timed_out`, the same value the proxy emits when the agent never answers at all within `proxy.internal.scrapeRequestTimeoutSecs`. The two have opposite remediations, and because the agent's 15s default trips well before the proxy's 90s, the agent-side leg was the dominant contributor to the merged series. **Dashboards and alerts matching `type="timed_out"` will stop counting agent-side scrape timeouts** — use `type=~"timed_out|upstream_timed_out"` to match both. This completes the label taxonomy started in 3.2.0, which split `upstream_error` / `content_too_large` out of `path_not_found`

- **`agent.internal.heartbeatCheckPauseMillis` is now validated (`> 0`) at startup.** It is the poll interval of the agent's keepalive loop, and `delay()` returns immediately for a non-positive duration, so `0` spun that loop without ever suspending or reaching a cancellation check — pinning an IO thread for the connection's lifetime. A non-positive value now fails fast with a clear message instead of silently hot-spinning
- **`HttpClientCache` no longer swallows JVM `Error`s when closing an HTTP client.** `closeQuietly` caught `Throwable`, downgrading an `OutOfMemoryError` to a warning; it now re-throws `Error` so the agent terminates rather than running in a corrupted state, matching the policy already applied in `AgentHttpService`, `Agent.handleConnectionFailure`, and `AgentGrpcService.connectAgent`. The cache's sweeper scope gained a `CoroutineExceptionHandler` so that if an `Error` does kill the sweeper, it is logged loudly rather than dying silently

### Bug Fixes

- Fix a registration race that could strand a scrape path pointing at a dead agent. `Proxy.removeAgentContext` swept the path map *before* invalidating the agent context, so a `registerPath` blocked on the path-map monitor during the sweep was released into an unguarded window — the in-lock validity re-check read a flag the remover had not set yet, and the sweep had already run. The context is now invalidated first, so a registration racing teardown is either rejected by the re-check or undone by the sweep. Symptom was a permanently inflated `proxy_scrape_requests{type="agent_disconnected"}` plus a retained dead `AgentContext`; scrape results themselves stayed correct
- Guard the background `HttpClientCache` sweeper against a throwing `HttpClient.close()`. The 3.2.0-era fix was correct but untested at the call site, so nothing pinned it against regression

### Documentation

- Correct the `proxy_scrape_requests` type-label tables in `docs/metrics-and-grafana.md` and the Monitoring page, which still described `path_not_found` as "Agent returned a non-200 status for the target" and omitted `upstream_error` and `content_too_large` entirely. Both tables now document the full label set and the proxy-side/agent-side pairs operators have to tell apart (`timed_out` / `upstream_timed_out`, `payload_too_large` / `content_too_large`)
- Rework the Troubleshooting timeout section around which timeout actually fired, and widen the `ProxyPayloadTooLarge` example alert to match `content_too_large` as well — its summary claimed to cover the size limit but only ever matched the proxy-side half

---

## [3.2.0] - 2026-06-13

### New Features

- Add an optional pre-shared agent token for authenticating agent gRPC connections: `--agent_token` / `AGENT_TOKEN` (config `proxy.agentToken` on the proxy, `agent.agentToken` on the agent). The agent sends the token as an `agent-token` gRPC metadata header; the proxy's `AgentTokenServerInterceptor` rejects any RPC with a missing or mismatched token (`Status.UNAUTHENTICATED`, constant-time comparison of equal-length SHA-256 digests so the token's length can't leak via timing). Empty (the default) preserves today's open behavior and logs a startup warning unless mutual TLS is configured. Resolved CLI > env > config; the value is never logged
- Add a per-CA HTTPS trust store for the agent's scrape client: `--https_truststore` / `--https_truststore_password` (env `HTTPS_TRUST_STORE_PATH` / `HTTPS_TRUST_STORE_PASSWORD`; config `agent.http.trustStorePath` / `agent.http.trustStorePassword`) verify HTTPS targets against a custom/private CA without disabling validation. Resolved CLI > env > config; password never logged; `--trust_all_x509` takes precedence; an empty path uses the JDK default trust store
- Add `ContainersSmokeTest` (`io.prometheus.containers`) — Testcontainers-based end-to-end smoke test that builds the proxy/agent Docker images and verifies a Prometheus → proxy → agent → endpoint scrape, gated on `RUN_CONTAINER_TESTS=true`
- Expand the container-test suite (`io.prometheus.containers`) beyond the smoke test with seven specs over real Netty/Docker — `ContainersProxyHttpTest` (404s, upstream-status passthrough, admin endpoints, proxy/agent `/metrics`, service discovery), `ContainersAgentTokenAuthTest` (token match + mismatch), `ContainersConsolidatedTest` (two-agent merge), `ContainersLargePayloadTest` (chunk + gzip reassembly), `ContainersReconnectTest` (agent reconnect after proxy replacement), `ContainersTlsTest` (server-only + mutual gRPC TLS), and `ContainersHttpsTargetTest` (trust-all positive/negative) — all gated on `RUN_CONTAINER_TESTS=true` and backed by a shared `support/ContainerTestSupport.kt`
- Add `ContainersScalingTest` — a parameter-driven Testcontainers spec that scales the system along its real load axes (agents × endpoints per agent, series per endpoint, consolidated fan-out, and scrape concurrency), verifies every path is scrapable, and asserts the proxy's `proxy_agent_map_size` / `proxy_path_map_size` gauges match the expected counts; tunable via `SCALE_*` env vars without recompiling
- Add `make container-tests` target with Docker context auto-detection so Testcontainers finds Docker Desktop's non-default socket on macOS
- Add `.github/workflows/container-tests.yml` to run the smoke test on push to master, on `workflow_dispatch`, and on PRs touching packaging files
- Add `make help` target listing every Make target with an auto-extracted description

### Security

- Mitigate the unauthenticated agent-registration / path-hijacking finding (`docs/security-agent-authentication.md`, item 1) with the optional pre-shared agent token above. Mutual TLS and network segmentation remain the recommended production posture; the token is a lightweight app-level control that complements them
- Prevent agent-supplied service-discovery labels from overriding the proxy-computed reserved keys (`__metrics_path__`, `agentName`, `hostName`): a colliding label key is now skipped with a warning, so a malicious or misconfigured agent can't redirect Prometheus to a different scrape target or spoof another agent's identity through a label name
- Redact query-parameter *values* (not just the `user:pass@` userinfo) everywhere a scrape URL is logged or echoed back to Prometheus, so secrets in `?token=…` / `?api_key=…` no longer leak at WARN
- Derive the agent `HttpClientCache` key from a per-process salted HMAC-SHA256 digest instead of the plaintext `username:password`, keeping the password out of the long-lived cache key
- Bound the agent's scrape response-body read: `buildScrapeResults()` previously called `bodyAsText()`, buffering the whole body into the heap *before* the size check, so a target with no `Content-Length` (chunked transfer) or an understated one could push the agent toward OOM regardless of `maxContentLengthMBytes`. It now reads at most `maxContentLength + 1` bytes via `bodyAsChannel().readRemaining()`, so the guard runs against a bounded buffer

### Behavior Changes

- Embedded agents (`startAsyncAgent`, `exitOnMissingConfig=false`) now throw the new public `io.prometheus.common.ConfigLoadException` on a config-load failure instead of calling `exitProcess(1)`; standalone agents and the proxy still exit
- `connectAgent()` rethrows JVM `Error`s instead of swallowing them into retry-forever, and logs full stack traces on connection failures
- `ProxyOptions` now validates `proxyPort` / `proxyAgentPort` (`1..65535`), gRPC timeouts (`-1` or `> 0`), `internal.scrapeRequestTimeoutSecs` / `staleAgentCheckPauseSecs` / `maxAgentInactivitySecs` (`> 0`), and `internal.maxUnzippedContentSizeMBytes` (`>= 0`, so `0` stays a valid "reject all" limit) at startup
- `BaseOptions` now validates `adminPort` / `metricsPort` (`1..65535`) and `AgentOptions` validates `scrapeTimeoutSecs` (`> 0`) at startup, matching the existing port/timeout checks — an out-of-range admin/metrics port or a non-positive scrape timeout (which made `withTimeout()` cancel every scrape immediately) now fails fast with a clear message instead of an opaque bind error
- Per-request call logging emits at DEBUG instead of INFO when `requestLoggingEnabled = true` (config default unchanged)
- `HttpClientCache.close()` sets a terminal flag so a scrape racing shutdown can't create and cache a fresh client into the closed cache
- Removed the deprecated `all` log level. `ALL` is vestigial from log4j 1.x; in logback the `Level` class is final and all levels are enabled by setting a logger to `TRACE`, so `Level.ALL` is marked deprecated. `logLevel = "all"` now fails fast at startup — use `"trace"` for the most verbose output

### Observability

- Add an `outcome` label to `proxy_scrape_request_latency_seconds` and record latency for the timeout and agent-disconnected paths (previously unrecorded)
- Label `proxy_start_time_seconds` with a per-process `launch_id`
- Count a scrape result dropped on connection-close as `agent_scrape_result_count{type="dropped"}`
- Log a malformed scrape-target `Content-Type` at WARN (was DEBUG)

### Bug Fixes

- Fix `DnsNameResolverProvider` and `PickFirstLoadBalancerProvider` missing from the shaded `agentJar`/`proxyJar` (shadow 9.4.2 silently drops same-named `META-INF/services` entries when both grpc-core and grpc-netty-shaded contribute one). Without the DNS provider, gRPC defaulted to the `unix` scheme on any non-IP hostname. Static service files under `src/shadow/resources/` re-register both providers
- Fix flaky `ProxyHttpRoutesTest` test that occasionally hit `Connection reset` — the existing TCP-connect probe only confirmed kernel-level SYN/ACK; replaced with an HTTP-level readiness probe that retries on `IOException`/`ClosedByteChannelException`
- Fix `appendQueryParams` URL-decoding the encoded query blob before concatenation (an encoded `&` / `#` inside a value could expand into extra params or a fragment); it now appends the already-encoded string verbatim
- Fix `writeResponsesToProxy` letting a per-response processing error block the HTTP handler until `scrapeRequestTimeoutSecs` (slow, misleading 503); it now fails that scrape request immediately
- Fix embedded `Agent.stop()` / `EmbeddedAgentInfo.shutdown()` spawning a zombie reconnect thread: it called the Guava `shutDown()` hook directly, tearing down the gRPC channel, servlets, and metrics without flipping Guava's `isRunning` flag, so the `run()` loop kept waiting `reconnectPauseSecs` and rebuilding a fresh channel to re-register with the proxy forever (also violating `shutdown()`'s "blocks until terminated" contract). It now routes through `stopSync()` — the service transitions to STOPPING so the loop exits, the cleanup hook runs exactly once, and the call blocks until TERMINATED. Standalone and harness shutdown paths are unchanged
- Fix `ProxyPathManager` advertising multi-segment paths it could never scrape: a registered `path` containing an embedded `/` (e.g. `app/metrics`) appeared in service discovery but 404'd at scrape time because the scrape route (`get("/*")`) matches exactly one segment. Such a path is now rejected at registration — the agent receives `valid = false` with a clear reason rather than silently serving a dead target (and without triggering a reconnect loop)

### Code Quality

- Code-review cleanup with no behavior change: extracted shared common-option assignment between `AgentOptions` / `ProxyOptions`, decomposed `Agent.run()`'s connection tasks behind one helper, collapsed the duplicated `ConfigWrappers` overloads, modeled basic-auth credentials as a `Credentials` value object, split the chunk-size field into a KB input plus derived bytes, replaced the stringly-typed path config with a typed `PathConfig`, and unified gRPC-default log formatting behind one helper
- Added a mutual-TLS rejection test and coverage for timeout-override resolution, the unknown-`scrapeId` header drop, wrapped-timeout detection, the chunk-size boundary, `AgentHttpService` `PayloadTooLarge` branches, `SslSettings` success paths, and `BaseOptions` URL/HTTP config loading; encode the gzipped response body once (was twice); removed the dead `SslSettings` scaffolding (now wired into the HTTPS trust store) and stale commented-out blocks
- Covered the previously-untested `EnvVars.getEnv(Int)` / `getEnv(Long)` invalid-value error paths: extracted `parseIntStrict` / `parseLongStrict` companion helpers (mirroring the existing `parseBooleanStrict`) so the parse-and-throw branches are testable without setting process env vars, and dropped a redundant default-fallback test
- Made `ProxyPathManager`'s `AgentContextInfo.agentContexts` an immutable `List` (mutations now replace the `pathMap` entry with a `copy()` rather than mutating a shared list), dropping the now-redundant defensive `.toList()` copies in the read accessors
- Further agent-layer and test tidy with no behavior change: dropped `Agent.startTimer`'s redundant self-passed parameter, simplified `AgentHttpService.isTimeoutException`, and folded the three writer coroutines' identical failure handling in `writeResponsesToProxyUntilDisconnected` behind one helper; extracted `ProxyHttpRoutes.mergeResponseResults` as a unit-testable seam (consolidated status / content-type selection) and added an in-process agent disconnect → reconnect → re-register regression test; replaced the fixed `Thread.sleep` in the agent-eviction tests with `eventually` and made the `HttpClientCache` concurrency test genuinely contend (multi-threaded dispatcher + start latch)

### Build & Tooling

- Remove the dead config keys `proxy.http.maxThreads` / `proxy.http.minThreads` (orphaned since the 1.4.0 Ktor-server migration removed the `threadPool(...)` call) and `proxy.internal.scrapeRequestCheckMillis` (orphaned since 3.0.0 replaced the timeout polling loop with `awaitCompleted`). No production code read them, so setting them had no effect; the keys and their regenerated `ConfigVals` fields are gone
- Annotate the unimplemented `config.conf` knobs `metrics.grpc.metricsEnabled`, `metrics.grpc.allMetricsReported`, and `internal.zipkin.grpcReportingEnabled` as `(not yet implemented)` so operators aren't misled — no production code reads them; they're left in place (with the note) to avoid regenerating `ConfigVals`
- Replace the `-PreleaseDate` / `-PbuildTime` Gradle property overrides with `ValueSource`-backed providers so `BuildConfig.APP_RELEASE_DATE` and `BuildConfig.BUILD_TIME` are read fresh on each build instead of being frozen by the configuration cache. The override flags are removed; release artifacts are no longer byte-for-byte reproducible
- Move detekt configuration from `etc/detekt/` to `config/detekt/` (standard detekt convention)
- Add `detekt` to the `lint` Makefile target so `make lint` runs `lintKotlinMain`, `lintKotlinTest`, and `detekt`
- Add `detekt-baseline` Makefile target wrapping `./gradlew detektBaseline`
- DRY the agent/proxy ShadowJar tasks behind a `configureFatJar(archiveName, mainClass)` helper; use `configurations.add(runtimeClasspath)` so the configuration stays a provider
- Refuse `make docker-push` when `VERSION` matches `*SNAPSHOT*` / `*-rc*` / `*-beta*` / `*-alpha*`
- Fail-fast `$(error)` guards on `VERSION` and `GRADLE_VERSION` if either can't be parsed
- Add `TSCFG_VERSION` variable so the tscfg jar version isn't duplicated inline
- Centralize `PLATFORMS`, `IMAGE_PREFIX`, `TSCFG_VERSION` at the top of the Makefile
- Standardize on `$(VAR)` form everywhere in the Makefile
- Replace `distro: build $(MAKE) jars` with `distro: build jars` (drop the recursive sub-make)
- Externalize the inline coverage-packages python to `scripts/coverage_packages.py`
- Annotate every Make target with `## descriptions` and add `make help`
- Add a `make all-tests` target that runs the full suite (`tests` + `container-tests`)
- Add `make scaling-tests` (forwards `SCALE_*` and `TEST_MAX_HEAP_SIZE`) plus six curated scaling presets — `scaling-paths`, `scaling-agents`, `scaling-payload`, `scaling-consolidated`, `scaling-concurrency`, `scaling-soak` — and an `all-scaling` aggregate; these are dev/stress aids, not run by `all-tests` or CI
- Honor `-PtestMaxHeapSize` / `TEST_MAX_HEAP_SIZE` to override the load-based forked-test JVM heap size for large scaling runs
- Add `make regen-certs` to rebuild the `testing/certs` TLS fixtures (CA + server + client) at 2048-bit with 100-year validity, preserving the `*.test.google.fr` SAN the harness relies on; the committed fixtures were regenerated and the container TLS/HTTPS specs mount them (no runtime openssl)
- Centralize scattered test port literals into a new `io.prometheus.common.TestPorts` object in the test source set, so unit/harness/container specs reference named constants and unit tests no longer pull in the Testcontainers support harness just for a port value
- Document the double `./gradlew wrapper` invocation in `upgrade-wrapper`
- Add missing `.PHONY` entries for `mini-tests` and the `coverage-*` family
- Move `ContainersSmokeTest` from `io.prometheus.harness` to a dedicated `io.prometheus.containers` package
- Switch the proxy/agent Docker images to the prebuilt `eclipse-temurin:25-jre` (Java 25 LTS) base instead of `alpine` + `apk add openjdk17-jre`, so builds are faster and not subject to Alpine-mirror stalls. The fat JAR remains Java 17 bytecode and runs unchanged on the newer JRE. The Ubuntu-based Temurin image publishes amd64, arm64, s390x, and ppc64le manifests, so the full multi-arch `make docker-push` platform set resolves and the images run on Apple Silicon (Alpine JRE images cover only amd64/arm64)
- Pin the `eclipse-temurin:25-jre` base image by its manifest-list digest in `etc/docker/{agent,proxy}.df` for reproducible builds (the tag is kept inline for readability); drop the no-op `-XX:+UnlockExperimentalVMOptions` / `-XX:+UseG1GC` ENTRYPOINT flags (G1 is the JDK 25 default GC and the remaining flags are non-experimental); and add `--enable-native-access=ALL-UNNAMED` and `--sun-misc-unsafe-memory-access=allow` to suppress the JDK 25 startup warnings from jansi's `System.load` and netty's deprecated `sun.misc.Unsafe` memory calls
- Pin the documentation toolchain (`zensical==0.0.45`, `mkdocs-material==9.7.6`) in `.github/workflows/docs.yml` for reproducible doc builds
- Harden the nginx reverse-proxy example image (`nginx/docker/Dockerfile`): switch the base from `nginx` (Debian) to `nginx:1.29-alpine` to clear a Snyk OS-package CVE while keeping the gRPC module, and add `RUN apk upgrade --no-cache` to pull patched Alpine package revisions (libxml2, xz-libs, libssl3/libcrypto3) at build time
- Run tests in CI and upload kover coverage to Codecov on each push and pull request
- Add `detekt` to the CI lint step (`./gradlew lintKotlinMain lintKotlinTest detekt`) so a detekt regression fails the build, mirroring `make lint` (detekt was a configured quality gate that no CI workflow actually invoked)
- Scope `netty-tcnative` and `jul-to-slf4j` as `runtimeOnly` (no compile-time references; still bundled in the fat JARs via `runtimeClasspath`)
- Drop the unused `kotlinx-datetime` dependency (catalog entry, library, and a commented-out usage), removing a transitive dependency the code never referenced

### Documentation

- Add a Kubernetes deployment guide (`website/prometheus-proxy/docs/kubernetes.md`) under a new top-level **Deployment** nav section that also hosts the existing Docker page. Covers the cluster topology (the agent runs inside each firewalled cluster and dials *out* to a centrally-reachable proxy that Prometheus scrapes), `Deployment` / `Service` / `ConfigMap` manifests for the proxy and agent, the standalone-Deployment and sidecar agent patterns, exposing the gRPC port to remote agents (`LoadBalancer` / HTTP/2 ingress), Prometheus integration via both a plain `scrape_config` and a Prometheus Operator `ServiceMonitor`, mounting TLS certs from a `Secret`, and wiring liveness/readiness probes to the `/ping` and `/healthcheck` admin endpoints. The manifests live in `src/test/kotlin/website/KubernetesExamples.txt` and are pulled into the page as `check_paths`-validated snippets
- Add a **Troubleshooting** page (new **Operations** nav section) — a symptom → cause → fix guide for the failures the system actually emits: the `unix`-scheme gRPC DNS error, `404` (path / `metrics_path` mismatch, multi-segment-path rejection), `503` (`no_agents` / `agent_disconnected` / `proxy_not_running`), `413 Payload Too Large`, scrape `timed_out`, `UNAUTHENTICATED: Missing or invalid agent token`, consolidated-mode registration rejections, and TLS handshake failures — each tied to the real log string and `proxy_scrape_requests` `type` label
- Add a **Running in Production** page (Operations) consolidating the security, high-availability (consolidated-mode redundancy vs. single-instance proxy), sizing/tuning, logging, and shutdown guidance scattered across the advanced/security/Kubernetes pages, ending in a pre-flight checklist
- Add a **Grafana & Alerting** page (Features) with import instructions and raw URLs for the shipped `grafana/prometheus-proxy.json` / `grafana/prometheus-agents.json` dashboards, plus ready-to-use Prometheus alerting rules (success rate, P99 latency, no agents connected, backlog growth, payload-too-large, eviction churn, agent connect failures) built on the documented metrics
- Add an **Example Configs** page (Configuration) walking through `examples/{simple,myapps,federate,tls-no-mutual-auth,tls-with-mutual-auth}.conf`, each imported as a whole-file snippet so the page can't drift from the committed configs
- Add a **Glossary** page (Overview) defining the core terms (proxy, agent, path / pathConfig, consolidated mode, chunking, heartbeat, service discovery, stale-agent cleanup, embedded agent, transport filter, `launch_id`), cross-linked to the relevant pages

### Dependency Updates

| Dependency             | Old           | New              |
|------------------------|---------------|------------------|
| Kotlin                 | 2.3.21        | 2.4.0            |
| Gradle wrapper         | 9.5.0         | 9.5.1            |
| Ktor                   | 3.4.3         | 3.5.0            |
| gRPC                   | 1.80.0        | 1.82.0           |
| Shadow plugin          | 8.3.7         | 9.4.2            |
| detekt                 | 1.23.8        | 2.0.0-alpha.3    |
| Typesafe Config        | 1.4.6         | 1.4.9            |
| BuildConfig plugin     | 6.0.9         | 6.0.10           |
| common-utils           | 2.8.1         | 2.9.1            |
| gradle-plugins         | 1.0.14        | 1.0.15           |
| Logback                | 1.5.32        | 1.5.34           |
| SLF4J                  | 2.0.17        | 2.0.18           |
| kotlin-logging         | 8.0.01        | 8.0.4            |
| Dropwizard metrics     | 4.2.38        | 4.2.39           |
| MockK                  | 1.14.9        | 1.14.11          |
| Testcontainers         | —             | 2.0.5            |

Pin `protobuf`/`protoc` (4.34.1 → 3.25.3) and `netty-tcnative` (2.0.77.Final → 2.0.75.Final) **down** to
the versions the gRPC 1.82.0 artifacts expect, keeping the generated stubs and native TLS binary-compatible
with grpc-netty-shaded.

---

## [3.1.1] - 2026-04-30

### New Features

- Add `-PoverrideReleaseDate` and `-PoverrideBuildTime` Gradle properties for reproducible builds (`BuildConfig.APP_RELEASE_DATE` and `BuildConfig.BUILD_TIME` now accept overrides instead of always reading the local clock)

### Bug Fixes

- Fix flaky `AgentTest` "Bug #1" coroutine backpressure test by replacing the timing-based probe with a deterministic
  `CompletableDeferred` gate plus Kotest `eventually()` for scheduler jitter
- Fix flaky `AgentHttpServiceTest` by replacing a fixed 100 ms post-`server.start` sleep with an active TCP-connect
  readiness probe (20 ms poll, 5 s deadline)

### Build & Tooling

- Centralize repository declarations in `settings.gradle.kts` via `dependencyResolutionManagement(FAIL_ON_PROJECT_REPOS)`; opt into `mavenLocal()` with `-PuseMavenLocal=true`
- Replace the `agentJar` / `proxyJar` zipTree-rewrap pattern with two `ShadowJar` tasks for configuration-cache safety on Gradle 9.x and one fewer redundant fat jar
- Drop the redundant `java` plugin (already applied transitively by `kotlin.jvm`)
- Use `tasks.named("generateProto")` instead of the `:generateProto` path string
- Mark internal `Utils` object as `internal` so it no longer leaks into the public API surface
- Hoist `formatter`, `releaseDate`, and `buildTime` out of the `buildConfig {}` block to top-level `val`s for reuse
  elsewhere in the script
- Centralize test server readiness in a shared `startServerAndGetPort` helper
- Add `check-gpg-env` Makefile target for GPG signing validation
- Fix the date format passed by the `build` and `local-build` Makefile targets to match the `MM/dd/yyyy` pattern parsed
  by `build.gradle.kts`
- Add Claude Code GitHub workflow

### Documentation

- Add KDoc to every `@Parameter` field on `BaseOptions`, `AgentOptions`, and `ProxyOptions`, every value of the `EnvVars` enum, the `Agent` and `Proxy` companion entry points, and `EmbeddedAgentInfo` — the supported public API now has full Dokka coverage with resolution-precedence, sentinel-value, and validation notes
- Trim `docs/packages.md` to advertise only the genuinely-public surface (`Agent`, `Proxy`, `AgentOptions`, `ProxyOptions`, `BaseOptions`, `EnvVars`, `EmbeddedAgentInfo`); remove dangling cross-references to internal types
- Refresh website docs and metrics-and-grafana reference

### Dependency Updates

| Dependency     | Old          | New          |
|----------------|--------------|--------------|
| Kotlin         | 2.3.20       | 2.3.21       |
| Gradle wrapper | 9.4.1        | 9.5.0        |
| Ktor           | 3.4.2        | 3.4.3        |
| serialization  | 1.10.0       | 1.11.0       |
| tcnative       | 2.0.74.Final | 2.0.77.Final |
| utils          | 2.7.1        | 2.8.1        |
| gradle-plugins | 1.0.12       | 1.0.14       |
| protobuf       | 0.9.6        | 0.10.0       |
| taskinfo       | 3.0.1        | 3.0.2        |

---

## [3.1.0] - 2026-04-04

### Breaking Changes

- **Maven coordinates changed**: Published to Maven Central as `com.pambrose:prometheus-proxy`
- JitPack is no longer used; all dependencies resolve from Maven Central

### New Features

- Add Zensical documentation site with comprehensive guides, code examples, and architecture diagrams
- Publish documentation to GitHub Pages via CI

### Build & Tooling

- Migrate publishing from JitPack to Maven Central using vanniktech maven-publish plugin
- Replace manual `maven-publish` + sources/javadoc JAR tasks with `mavenPublishing` DSL
- Remove JitPack plugin resolution strategy from `settings.gradle.kts`
- Remove `jitpack.yml`
- Add GPG signing for Maven Central (skipped when no key is provided)
- Add `google()` repository to build script
- Add `overrideVersion` property support for snapshot publishing
- Import `VisibilityModifier` directly instead of using fully qualified name in Dokka config

### Documentation

- Add full Zensical documentation site in `website/prometheus-proxy/` with 13 pages covering architecture, getting started, configuration, security/TLS, Docker, embedded agent, service discovery, monitoring, CLI reference, and advanced topics
- Add code example snippets in `src/test/kotlin/website/*.txt` imported via pymdownx.snippets
- Extract Java/Kotlin code examples into compilable source files (`EmbeddedAgentJavaExample.java`, `EmbeddedAgentKotlinExample.kt`) so API changes are caught by the compiler
- Add mkdocs-material dependency to CI workflow and Makefile for material theme support
- Add KDocs nav entry with `material/book-open-page-variant` icon linking to Dokka API docs
- Add API Reference section and grid card layouts for Next Steps on index, getting-started, and configuration pages
- Add markdown extensions: `admonition`, `pymdownx.details`, `attr_list`, `md_in_html`, `pymdownx.emoji` with material icon support
- Update `zensical.toml`: dark mode default, navigation tabs, snippet base paths, Mermaid support, GitHub social link
- Fix KDocs nav redirect 404 by renaming `kdocs.md` to `api.md` to avoid path conflict with Dokka output
- Fix GitHub Actions docs workflow to use correct `working-directory` and artifact path
- Update `README.md` with Maven Central badge, documentation site link, and dependency coordinates
- Update `CLAUDE.md` with documentation site and publishing sections
- Update `llms.txt` with Maven Central link and documentation site reference

### Dependencies

- Bump utils to 2.7.1
- Bump Kotest to 6.1.10, Ktor to 3.4.2, Logback to 1.5.32
- Bump gradle-plugins to 1.0.12, Protoc to 4.34.1, Dropwizard to 4.2.38
- Bump Dokka to 2.2.0, maven-publish plugin to 0.36.0, Kover to 0.9.8

### Metrics & Observability

- Add new proxy metrics: `proxy_chunk_validation_failures_total`, `proxy_chunked_transfers_abandoned_total`, `proxy_agent_displacement_total`, `proxy_scrape_response_bytes`
- Convert proxy and agent latency metrics from summaries to histograms
- Add new agent metrics: `agent_client_cache_size`, `agent_scrape_backlog_size`
- Add `path` and `encoding` labels to proxy response metrics
- Rebuild Grafana dashboards for new metric schema
- Add `docs/metrics-and-grafana.md` with complete metrics reference and PromQL examples

### Bug Fixes

- Fix flaky `HttpClientCacheTest` by ensuring deterministic LRU eviction order
- Fix scrape response bytes metric to observe correct unzipped size

### Misc

- Use portable bash shebang (`#!/usr/bin/env bash`) in `bin/` scripts
- Extract Docker image version from `build.gradle.kts` in `bin/` scripts
- Remove `.superset` config files
- Remove legacy files and clean up `.gitignore`

---

## [3.0.3] - 2026-03-18

### Dependencies

- Upgrade Kotlin to 2.3.20, Gradle wrapper to 9.4.0, gRPC to 1.80.0, Kotest to 6.1.7, Protoc to 4.34.0

### Build & Tooling

- Extract JitPack URLs into reusable Makefile variables
- Enable Gradle configuration caching and daemon
- Use `forEach` instead of `map` in coroutine launches for clarity in tests

### Documentation

- Remove outdated GEMINI.md, AGENTS.md, and OpenSpec instructions
- Clean up CLAUDE.md

---

## [3.0.1] - 2026-02-28

### Build & Tooling

- Add homepage link to plugins configuration in build.gradle.kts
- Update dependency management and plugin versions
- Update .gitignore to include test configuration files

### Documentation

- Add GitHub workflow commands and API documentation section to README

---

## [3.0.0] - 2026-02-15

### Bug Fixes

- Fix integer overflow in `ChunkedContext.totalByteCount` (Int -> Long)
- Fix chunk checksum calculation to use actual byte count instead of full buffer size
- Fix `toScrapeResponseHeader` to propagate actual `srZipped` value (was hardcoded to `true`)
- Fix `IOException` error code from `NotFound` (404) to `ServiceUnavailable` (503)
- Fix catch-all HTTP exception handler from `NotFound` (404) to `InternalServerError` (500)
- Fix OpenMetrics `# EOF` marker handling in consolidated responses
- Fix `parseHostPort` to strip brackets from IPv6 addresses
- Fix TOCTOU race in `AgentContextCleanupService`
- Fix negative `scrapeRequestBacklogSize` with atomic CAS-loop decrement
- Fix `ConcurrentModificationException` in `ProxyPathManager.removePathsForAgentId`
- Fix `HttpClientCache.close()` deadlock
- Fix idle HTTP clients now closed on eviction (previously only marked for close)
- Fix `AgentHttpService` now properly closed during agent shutdown (resource leak)
- Fix path registration concurrency by moving gRPC calls outside the mutex
- Fix `AgentClientInterceptor` to use the `next` channel parameter
- Fix synchronized `agentId` assignment in `AgentClientInterceptor`
- Fix `ScrapeRequestWrapper.markComplete()` is now idempotent via `AtomicBoolean.compareAndSet`
- Fix `runCatching` replaced with `runCatchingCancellable` to avoid swallowing `CancellationException`
- Fix orphaned `ChunkedContext` cleanup on stream failure
- Fix credential leak in `HttpClientCache` logs
- Fix password `CharArray` zeroed after use in `SslSettings.getKeyStore`
- Fix `FileInputStream` resource leak in `SslSettings`
- Fix URL sanitization in agent logs to strip credentials before logging

### New Features

- Content size limits to prevent zip bombs and unbounded memory
- Unary RPC deadline (`agent.grpc.unaryDeadlineSecs`, default 30s)
- Graceful scrape request failure on agent disconnect
- Consolidated/non-consolidated mismatch rejection
- Authorization header TLS warning
- Bounded scrape request channel with configurable backpressure
- Outer scrape timeout as safety net beyond Ktor client timeout
- Strict env var parsing for booleans and integers
- Input validation for `parseHostPort` and `parsePort`
- TLS config validation

### Refactoring

- `ScrapeResults` fields changed from `var` to `val` (fully immutable)
- `ResponseResults` and `ScrapeRequestResponse` converted to immutable data classes
- `ProxyUtils` response functions now return values instead of mutating
- `AgentContextManager` and `ScrapeRequestManager` maps made private
- gRPC metadata constants consolidated into `GrpcConstants`
- Config file moved: `etc/config/config.conf` -> `config/config.conf`
- Scrape request queue changed from `Channel` to `ConcurrentLinkedQueue` with notifier
- Scrape request polling loop replaced with event-driven `awaitCompleted()` suspension

### Dependencies

- Kotlin 2.2.20 -> 2.3.10, Gradle 8.x -> 9.2.0
- Ktor 3.2.3 -> 3.4.0, gRPC 1.75.0 -> 1.79.0, JCommander 2.0 -> 3.0
- Kotest 6.0.3 -> 6.1.3, Logback 1.5.18 -> 1.5.31
- Add MockK 1.14.9 for mocking support

### CI/CD

- Add GitHub Actions CI workflow
- Add GitHub Actions workflow for Dokka API documentation
- Remove Travis CI configuration

### Testing

- ~26,000+ lines of new unit tests added
- Tests reorganized into agent, proxy, common, and misc packages
- Add MockK for mocking support

### Breaking Changes

- Default scrape failure status changed from 404 to 503
- IOException scrape error changed from 404 to 503
- New HTTP status codes: 413 (zip bomb), 502 (invalid gzip/chunk), 503 (agent disconnected)
- Content size limits enforced by default (10 MB)
- Unary RPC deadline enforced (30s)
- Retry policy: only 5xx (previously retried on any non-success except 404)
- Strict boolean env vars (`"true"`/`"false"` only)
- JCommander 2.0 -> 3.0
- Kotlin 2.3.10 / Gradle 9.2.0 required

---

## [2.4.0] - 2025-09-10

### Dependencies

- Refactor dependency management in build.gradle.kts and libs.versions.toml
- Update gRPC, Jetty, Kotest, Dropwizard, and tcnative versions
- Upgrade Kotlin to 2.2.20

---

## [2.3.0] - 2025-08-13

### Misc

- Fix formatting and capitalization in README.md
- Dependency updates

---

## [2.2.0] - 2025-06-25

### Misc

- Dependency updates
- Project cleanup

---

## [2.1.0] - 2025-03-22

### Improvements

- Refactor coroutine dispatchers to use IO for better performance
- Refactor coroutine exception handling for improved safety
- Refactor atomic operations for improved clarity

### Dependencies

- Upgrade Kotlin to 2.1.20

---

## [2.0.0] - 2025-02-14

### New Features

- Add gRPC keepalive support

---

## [1.23.2] - 2025-02-10

### Dependencies

- Update jars

---

## [1.23.1] - 2024-12-09

### Bug Fixes

- Catch and report exceptions on labels JSON deserialization
- Fix platform type issue
- Default Plain content types to charset UTF-8
- Add charset to JSON values

### Improvements

- Add logging to `--debug` option
- Replace explicit size check with `.isNotEmpty()` call

### Dependencies

- Update Ktor and logging jars

---

## [1.23.0] - 2024-11-29

### New Features

- Add support for gRPC reflection
- Add support for service discovery labels in pathConfigs
- Remove krotodc library

### Build

- Convert build.gradle to build.gradle.kts
- Change minimum JDK from 17 to 11

### Dependencies

- Upgrade to Kotlin 2.1.0, Ktor 3.0.1, gRPC 1.68.2

---

## [1.22.0] - 2024-06-11

### Misc

- Misc refactoring
- Fix detekt complaints
- Update Copyright date

### Dependencies

- Update logging and Kotlin jars

---

## [1.21.0] - 2024-01-06

### Dependencies

- Upgrade to Kotlin 1.9.22

---

## [1.20.0] - 2023-12-11

### Improvements

- Refactor configuration handling in Agent and Proxy classes

### Dependencies

- Update Kotlin and gRPC versions
- Update Kotlinter, ktor-client, ktor-server, and other dependencies
- Update Gradle wrapper

---

## [1.19.0] - 2023-11-02

### Dependencies

- Upgrade to Kotlin 1.9.20
- Upgrade to Kotlinter 4.0.0
- Update jars

---

## [1.18.0] - 2023-07-19

### Improvements

- Convert try/catch statements to `runCatching`
- Suppress warnings on functions intended for embedded client usage

### Dependencies

- Kotlin 1.9.0, Ktor 2.3.1, gRPC 1.56.1, Dropwizard 4.2.19
- Gradle 8.2.1

---

## [1.17.0] - 2023-05-16

### New Features

- Add krotodc data classes

### Dependencies

- Update jars

---

## [1.16.0] - 2023-04-11

### Dependencies

- Update jars
- Upgrade to Kotlin 1.8.20

---

## [1.15.0] - 2022-12-14

### New Features

- Add support for using nginx as a reverse proxy for prometheus_proxy

### Dependencies

- Update gRPC, Jetty, and Ktor jars

---

## [1.14.2] - 2022-11-26

### Bug Fixes

- Fix README.md typo
- Fix service discovery format problem (#83)

---

## [1.14.1] - 2022-10-14

### Build

- Update Dockerfiles from openjdk11-jre to openjdk17-jre

---

## [1.14.0] - 2022-08-30

### New Features

- Add support for agent `scrapeMaxRetries`
- Add example of how to scrape Prometheus from the agent

### Dependencies

- Upgrade to Ktor 2.1.0, Kotlin 1.7.10, gRPC 1.49.0, Dropwizard 4.2.11

---

## [1.13.0] - 2022-03-03

### Dependencies

- Update jars

---

## [1.12.0] - 2022-01-13

### New Features

- Add Authorization header to proxied requests (#70)

### Improvements

- Convert to Ktor 2.0

### Dependencies

- Upgrade jars

---

## [1.11.0] - 2021-12-14

### Dependencies

- Update jars

---

## [1.10.0] - 2021-06-25

### New Features

- Multiplatform Docker images (#64)

### Dependencies

- Upgrade jars
- Revert Gradle to 6.8.3

---

## [1.10.1] - 2021-06-26

### Bug Fixes

- Fix missing sources (#66)

### Misc

- Remove wercker.yml config

---

## [1.9.1] - 2021-05-23

### Dependencies

- Update jars

---

## [1.9.0] - 2021-05-01

### Improvements

- Remove no-cache HTTP directive
- Code cleanup

### Dependencies

- Upgrade to Kotlin 1.5.0
- Update jars

---

## [1.8.8] - 2021-02-03

### Dependencies

- Update jars

---

## [1.8.7] - 2020-12-04

### Dependencies

- Update jars

---

## [1.8.6] - 2020-10-08

### Dependencies

- Upgrade to Kotlin 1.4.10

---

## [1.8.5] - 2020-09-03

### Dependencies

- Update jars

---

## [1.8.4] - 2020-09-03

### Dependencies

- Update jars

---

## [1.8.3] - 2020-09-01

### Dependencies

- Update jars

---

## [1.8.1] - 2020-08-31

### Documentation

- Update README.md

---

## [1.8.0] - 2020-08-28

### Dependencies

- Update jars

---

## [1.7.1] - 2020-08-12

### Dependencies

- Update jars

---

## [1.7.0] - 2020-07-08

### Dependencies

- Update jars

---

## [1.6.4] - 2020-04-30

### Dependencies

- Update jars

---

## [1.6.3] - 2019-12-21

### Dependencies

- Update jars

---

## [1.6.2] - 2019-12-18

### Dependencies

- Update jars

---

## [1.6.1] - 2019-12-15

### Bug Fixes

- Minor fixes

---

## [1.6.0] - 2019-12-15

### Improvements

- Update Docker scripts

---

## [1.5.0] - 2019-12-04

### Dependencies

- Update jars

---

## [1.4.5] - 2019-11-22

### Dependencies

- Update jars

---

## [1.4.4] - 2019-11-22

### Dependencies

- Update jars

---

## [1.4.3] - 2019-11-18

### Dependencies

- Update jars

---

## [1.4.2] - 2019-11-15

### Bug Fixes

- Fix utils jar issue

---

## [1.4.1] - 2019-11-14

### Bug Fixes

- Minor fixes

---

## [1.4.0] - 2019-11-14

### Improvements

- Convert from Maven to Gradle build system
- Convert from Java to Kotlin coroutines for gRPC streaming
- Replace Spark HTTP framework with Ktor
- Replace OkHttp client with Ktor HTTP client
- Modernize project structure

### Documentation

- Minor version and proxy/agent port corrections (#21)
- Added network diagram and other clarifications (#19)

---

## [1.3.10] - 2019-01-18

### Documentation

- Added network diagram and other clarifications (#19)
- Make app names consistent with diagram in README.md

---

## [1.3.9] - 2019-01-03

### Dependencies

- Update jars

---

## [1.3.8] - 2018-12-08

### Dependencies

- Update jars

---

## [1.3.7] - 2018-09-18

### Dependencies

- Update jars

---

## [1.3.6] - 2018-04-08

### Misc

- Cleanup compiler warnings

---

## [1.3.5] - 2018-04-08

### Dependencies

- Update jars

---

## [1.3.4] - 2018-03-02

### Dependencies

- Update jars

---

## [1.3.3] - 2018-01-25

### Dependencies

- Update jars

---

## [1.3.2] - 2018-01-03

### Misc

- Remove ConfigVals.java from Code Climate review

---

## [1.3.1] - 2017-12-29

### Improvements

- Add Kotlin idioms

---

## [1.3.0] - 2017-12-24

### New Features

- Convert codebase from Java to Kotlin

---

## [1.2.5] - 2017-12-07

### Dependencies

- Update gRPC, Spark, OkHttp, Metrics, and Brave jars

---

## [1.2.4] - 2017-11-06

### Dependencies

- Update jars

---

## [1.2.3] - 2017-05-24

### Dependencies

- Update jars

---

## [1.2.2] - 2017-04-30

### Dependencies

- Update jars

---

## [1.2.1] - 2017-04-30

### Bug Fixes

- Minor fixes

---

## [1.2.0] - 2017-04-29

### Improvements

- Minor improvements

---

## [1.1.0] - 2017-04-28

### New Features

- Add agent and proxy Grafana dashboards

---

## [1.0.0] - 2017-04-26

### Initial Release

- Prometheus Proxy enabling Prometheus to scrape metrics from endpoints behind firewalls
- **Proxy** component runs alongside Prometheus outside the firewall
- **Agent** component runs inside the firewall with monitored services
- gRPC-based communication between proxy and agent
- Streaming scrape request/response via gRPC server/client streams
- Docker support with Alpine/OpenJDK base containers
- Docker Compose configuration
- Typesafe Config (HOCON) configuration support
- CLI argument parsing with JCommander
- Prometheus metrics for agent and proxy
- Zipkin distributed tracing support
- Agent heartbeat and inactive agent cleanup
- InProcess gRPC transport for testing
- Logback logging
- Maven build with wrapper
- Travis CI and Wercker CI support
- Code Climate integration
