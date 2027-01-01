---
icon: lucide/lock
description: >-
  Encrypt the agents' connections to the proxy with TLS, with or without mutual authentication: creating certificates,
  setting them from files or environment variables, and confirming it's on.
---

# TLS Setup

## Requirements

### TLS without Mutual Authentication

Server-side TLS authenticates the proxy to the agent:

| Component | Required Files                                                       |
|:----------|:---------------------------------------------------------------------|
| **Proxy** | `certChainFilePath` (server cert), `privateKeyFilePath` (server key) |
| **Agent** | `trustCertCollectionFilePath` (CA cert)                              |

For a proxy certificate a public CA issued, as one behind a cloud load balancer or a managed TLS front end has, the
agent needs no CA file: set `agent.tls.enabled = true` (`--tls`, `TLS_ENABLED`), and it trusts the certificate by the
JVM's trust store; an embedded agent sets it too
([Every Setting, Every Way](../embedded-agent.md#every-setting-every-way)). A trust collection or a client certificate
turns TLS on without it.

### TLS with Mutual Authentication

Both sides authenticate each other:

| Component | Required Files                                                           |
|:----------|:-------------------------------------------------------------------------|
| **Proxy** | `certChainFilePath`, `privateKeyFilePath`, `trustCertCollectionFilePath` |
| **Agent** | `certChainFilePath`, `privateKeyFilePath`, `trustCertCollectionFilePath` |

Each file can be given as its PEM text instead, in a setting or an environment variable; see
[Certificates as Environment Variables](#certificates-as-environment-variables). The
[Kubernetes Demo](../kubernetes-demo.md#mutual-tls-refuses-an-agent-without-a-certificate) runs mutual TLS between the
Helm charts, and shows the proxy refusing an agent that has the token but no client certificate, as the
[Rust Demo](../rust-demo.md#a-stolen-machine) does with agents embedded in programs.

!!! note "TLS provider"

    Since 4.1.0 the fat JARs and the Docker images use OpenSSL (BoringSSL) for TLS on Linux (x86_64,
    aarch_64), macOS (x86_64, aarch_64), and Windows (x86_64), and fall back to the JDK's TLS elsewhere.
    Certificates, keys, and the TLS options are used as before, but anything that differs between the two
    providers, such as the default cipher suites, now follows BoringSSL.

## Creating Certificates

For a deployment, create a private CA and sign the proxy's certificate with it, and for mutual TLS each
agent's too. With OpenSSL, or the LibreSSL that macOS ships:

```bash
PROXY_HOST=proxy.example.com   # the name agents use to reach the proxy

# A private CA, which both sides trust
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:4096 -out ca.key
openssl req -x509 -new -key ca.key -sha256 -days 3650 -subj "/CN=prometheus-proxy CA" \
  -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" -out ca.crt

# The proxy's certificate, for PROXY_HOST
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out server.key
openssl req -new -key server.key -subj "/CN=$PROXY_HOST" -out server.csr
openssl x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial -sha256 -days 825 \
  -extfile <(printf 'subjectAltName=DNS:%s\nextendedKeyUsage=serverAuth\n' "$PROXY_HOST") -out server.crt

# An agent's certificate, for mutual TLS
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out client.key
openssl req -new -key client.key -subj "/CN=agent-1" -out client.csr
openssl x509 -req -in client.csr -CA ca.crt -CAkey ca.key -CAcreateserial -sha256 -days 825 \
  -extfile <(printf 'extendedKeyUsage=clientAuth\n') -out client.crt
```

The proxy takes `server.crt` and `server.key`, and for mutual TLS `ca.crt`; each agent takes `ca.crt`, and for
mutual TLS `client.crt` and `client.key`, as in [Configuration](#configuration) below. Repeat the last three commands
with another name for each further agent.

`PROXY_HOST` must be the name agents dial, in `--proxy` or `agent.proxy.hostname`: the agent checks it against the
certificate's subject alternative name. For an IP address, write `IP:%s` in place of `DNS:%s`. In an HA pair, sign
every proxy's certificate with the same CA, since an agent uses one trust store for all its endpoints. `ca.key` signs
every certificate, so keep it off the proxy and agent hosts.

Each certificate stops working at its expiry, `-days` after it was signed, and the proxy and agents report when:
`proxy_tls_cert_expiry_timestamp_seconds` and `agent_tls_cert_expiry_timestamp_seconds` give the first expiry in each
collection they were given (see [Monitoring](../monitoring.md#proxy-metrics)), and the
[alerting rules](../grafana.md#alerting-rules)' `ProxyTlsCertExpiringSoon` and `AgentTlsCertExpiringSoon` warn 14 days
ahead.

### Renewing a Certificate

The proxy and the agents read their certificates only at startup. Restart each one whose certificate, key, or CA
changed, or it goes on with the old one. Nothing fails at first: when the proxy's old certificate expires, the agents
that are connected stay connected, and each is refused the next time it connects. The expiry metrics and alerts above
go by the certificates in use, so they still warn about one that was renewed without a restart.

On Kubernetes, a mounted `Secret`'s new files reach the pod within a minute or two, but don't restart it:

```bash
kubectl rollout restart deploy/prometheus-proxy --namespace monitoring
```

Where something renews the certificates by itself, as cert-manager does, have something restart the Deployment too.
[Reloader](https://github.com/stakater/Reloader), for one, restarts a Deployment annotated with
`reloader.stakater.com/auto: "true"` each time a `Secret` it uses changes.

### Private Keys { #private-keys }

The commands above write private keys the proxy and the agents can use. One from another tool has to be:

- an RSA key, or an EC key on the P-256 or P-384 curve;
- in PEM, as PKCS#8, which begins with `-----BEGIN PRIVATE KEY-----`, or in the older form,
  `-----BEGIN RSA PRIVATE KEY-----` or `-----BEGIN EC PRIVATE KEY-----`, which cert-manager writes by default;
- without a passphrase. To take one off, which asks for it:

```bash
openssl pkcs8 -topk8 -nocrypt -in encrypted.key -out server.key
```

The proxy refuses to start with a key that isn't its certificate's. An agent doesn't check its own, and a proxy that
asks for a client certificate then refuses its connection.

??? note "Through 4.11.0"

    Only PKCS#8 worked: the proxy and the agents refused to start with an older form, as `Input stream does not contain
    valid private key`. The command above converts one, and cert-manager writes PKCS#8 for a `Certificate` with
    `privateKey.encoding: PKCS8`. A proxy whose key wasn't its certificate's started, and every agent's TLS handshake
    failed.

## Configuration

### Without Mutual Authentication

=== "Config file"

    ```hocon
    --8<-- "TlsExamples.txt:tls-no-mutual-conf"
    ```

=== "Command line"

    ```bash
    --8<-- "TlsExamples.txt:tls-no-mutual-proxy-cli"
    ```

    ```bash
    --8<-- "TlsExamples.txt:tls-no-mutual-agent-cli"
    ```

### With Mutual Authentication

=== "Config file"

    ```hocon
    --8<-- "TlsExamples.txt:tls-mutual-conf"
    ```

=== "Command line"

    ```bash
    --8<-- "TlsExamples.txt:tls-mutual-proxy-cli"
    ```

    ```bash
    --8<-- "TlsExamples.txt:tls-mutual-agent-cli"
    ```

## Confirm It's On

The agent logs how it connected, each time it does:

```text
Connected to proxy at proxy.example.com:50051 using TLS (no mutual auth)
```

With a client certificate, it says `using TLS with mutual auth`. `using plaintext` means it has no TLS settings,
and it can't connect to a proxy that serves TLS. The [proxy's](../web-dashboard.md#the-settings-layout) and the
[agent's](../agent-dashboard.md#the-settings-view) dashboards show the same in their Settings views' TLS row.

An `https://` in front of the proxy's address doesn't turn TLS on: the agent drops the scheme, and without TLS settings
warns that it connects in plaintext.

From any host that can reach the proxy's agent port, OpenSSL shows the certificate the proxy serves, and whether it
chains to your CA:

```bash
openssl s_client -connect proxy.example.com:50051 -CAfile ca.crt </dev/null 2>/dev/null \
  | grep -E 'subject=|Verify return code'
```

```text
subject=CN=proxy.example.com
Verify return code: 0 (ok)
```

Any other return code means the agents won't trust it either: `21` (`unable to verify the first certificate`) is a
certificate your CA didn't sign. LibreSSL, as macOS ships it, writes the subject as `subject=/CN=proxy.example.com`.

## Using the Included Test Certificates

The repository includes test certificates for development:

```bash
# Proxy with TLS (no mutual auth) using included certs
java -jar prometheus-proxy.jar --config examples/tls-no-mutual-auth.conf

# Agent with TLS (no mutual auth) using included certs
java -jar prometheus-agent.jar --config examples/tls-no-mutual-auth.conf
```

For mutual auth:

```bash
java -jar prometheus-proxy.jar --config examples/tls-with-mutual-auth.conf
java -jar prometheus-agent.jar --config examples/tls-with-mutual-auth.conf
```

!!! warning "Test certificates only"

    The certificates in `testing/certs/` are for development and testing only.
    Generate your own certificates for production deployments.

## Certificates as Environment Variables

Since 4.6.0, each certificate and key can be given as its PEM text rather than as a file. This suits a platform that
passes secrets as environment variables, such as ECS, Cloud Run, Azure Container Apps, DigitalOcean, or Railway, and
the Docker images, which have no shell to write a variable out to a file:

| File setting                  | PEM setting              | PEM environment variable    |
|:------------------------------|:-------------------------|:----------------------------|
| `certChainFilePath`           | `certChainPem`           | `CERT_CHAIN_PEM`            |
| `privateKeyFilePath`          | `privateKeyPem`          | `PRIVATE_KEY_PEM`           |
| `trustCertCollectionFilePath` | `trustCertCollectionPem` | `TRUST_CERT_COLLECTION_PEM` |

The settings sit under `proxy.tls` and `agent.tls`, beside the file settings, and the variables apply to whichever of
the two reads them. A value can be:

- the PEM text, line breaks and all, as `"$(cat server.key)"` gives it, with any text before its first `-----BEGIN`
  line, such as the `Bag Attributes` lines `openssl pkcs12` writes, skipped;
- its base64, on one line, for a variable field that takes one line: `base64 < server.crt | tr -d '\n'`;
- the PEM on one line, with each line break written as `\n`.

Give each piece as a file or as PEM, not both: the proxy and the agent refuse a file and a PEM for the same piece. As
with files, a certificate chain and a private key turn TLS on, and a trust collection alone turns it on for an agent.
Only whether a PEM setting is set is logged, never its value, and there are no command-line options for them, so a
key never shows in a process listing. An [embedded agent](../embedded-agent.md#configuring-in-code) takes them in
code, with `trustCertificatePem` and `clientCertificatePem`. The
[Ktor Demo](../ktor-demo.md#secrets-from-the-environment) runs this way: its proxy takes its certificate and key in
`CERT_CHAIN_PEM` and `PRIVATE_KEY_PEM`, and its app's agent the certificate to trust in `PROMETHEUS_PROXY_CERT`, with
no file mounted. The [nginx Demo](../nginx-demo.md#two-agents-reach-the-proxy-through-nginx-over-tls) ends the agents'
TLS at nginx instead.

## TLS with Docker

Mount certificate files into the container:

```bash
--8<-- "DockerExamples.txt:docker-tls"
```

Or give them as [environment variables](#certificates-as-environment-variables), with no file mounted:

```bash
--8<-- "DockerExamples.txt:docker-tls-pem"
```

## Override Authority

When the proxy's certificate doesn't list the host name the agent dials among its subject alternative names, as with
a test certificate, or one issued to a fixed name as on [Cloud Platforms](../cloud-platforms.md#securing-the-link),
name the one it does list. Do so too when the agent dials a name with an underscore, such as `prom_proxy`, even if the
certificate lists it, since Java can't check a certificate for such a name. The name you give can't have an underscore
either:

```hocon
agent.tls.overrideAuthority = "expected.hostname.com"
```

Or via CLI:

```bash
java -jar prometheus-agent.jar --override expected.hostname.com --config agent.conf
```

## Example Config Files

The repository includes complete TLS configuration examples:

| File                                                                                                                                | Description               |
|:------------------------------------------------------------------------------------------------------------------------------------|:--------------------------|
| [`examples/tls-no-mutual-auth.conf`](https://github.com/pambrose/prometheus-proxy/blob/master/examples/tls-no-mutual-auth.conf)     | Server-side TLS only      |
| [`examples/tls-with-mutual-auth.conf`](https://github.com/pambrose/prometheus-proxy/blob/master/examples/tls-with-mutual-auth.conf) | Mutual TLS authentication |

The [gRPC TLS documentation](https://github.com/grpc/grpc-java/tree/master/examples/example-tls) covers TLS for gRPC
in more depth.
