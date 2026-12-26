//! The agent over TLS, by real handshakes with a proxy that has the repository's test certificates.

use std::{env, process::Command};

use rcgen::{BasicConstraints, CertificateParams, IsCa, KeyPair, date_time_ymd};
use tonic::transport::{Certificate, Identity, ServerTlsConfig};

use super::{
    Path, Tls,
    proxy::{FakeProxy, Network, Running, serving_metrics, up},
};
use crate::Builder;

/// A host the proxy's certificate names, and the CA that signed it.
const NAMED: &str = "foo.test.google.fr:50051";
pub(super) const CA: &str = include_str!("../../../testing/certs/ca.pem");
const CLIENT: (&str, &str) =
    (include_str!("../../../testing/certs/client.pem"), include_str!("../../../testing/certs/client.key"));
/// A client certificate of another CA's.
const STRANGER: (&str, &str) = (
    include_str!("../../../testing/certs/other-ca-client.pem"),
    include_str!("../../../testing/certs/other-ca-client.key"),
);

/// An agent that connects to the proxy at `address` with `tls`, which asks for a client certificate if `mutual`.
async fn connect(address: &str, tls: Tls, mutual: bool) -> (FakeProxy, Running) {
    connect_as(serving_metrics().tls(tls), address, mutual).await
}

async fn connect_as(settings: Builder, address: &str, mutual: bool) -> (FakeProxy, Running) {
    let certificate = Identity::from_pem(
        include_str!("../../../testing/certs/server1.pem"),
        include_str!("../../../testing/certs/server1.key"),
    );
    let mut config = ServerTlsConfig::new().identity(certificate);
    if mutual {
        config = config.client_ca_root(Certificate::from_pem(CA));
    }
    let network = Network::new();
    let proxy = FakeProxy::start_as(&network, address, |server| server.tls_config(config).unwrap());
    let agent = network.run(settings.proxy(address)).await;
    (proxy, agent)
}

fn trusting_ca() -> Tls {
    Tls::new().ca_certificate(CA)
}

#[tokio::test(start_paused = true)]
async fn the_proxys_certificate_has_to_name_its_host() {
    const OTHER: &str = "10.0.0.1:50051";
    for (address, tls, authority) in [
        (NAMED, trusting_ca(), Some(NAMED)),
        // A reverse proxy can choose by the name where a call goes
        (OTHER, trusting_ca().server_name("foo.test.google.fr"), Some("foo.test.google.fr")),
        ("192.168.1.3:50051", trusting_ca(), Some("192.168.1.3:50051")),
        (OTHER, trusting_ca(), None),
        (NAMED, trusting_ca().server_name("other.example.com"), None),
    ] {
        let (proxy, agent) = connect(address, tls, false).await;
        assert_eq!(proxy.state().authority.as_deref(), authority, "{address}: {}", agent.log.text());
        assert_eq!(agent.status.is_connected(), authority.is_some(), "{address}");
        assert_eq!(agent.log.count("certificate not valid for name"), usize::from(authority.is_none()), "{address}");
    }
}

#[tokio::test(start_paused = true)]
async fn a_proxy_that_asks_for_a_certificate_gets_the_agents() {
    let with = |(certificate, key): (&str, &str)| trusting_ca().client_certificate(certificate, key);
    for (tls, is_connected) in [(with(CLIENT), true), (with(STRANGER), false), (trusting_ca(), false)] {
        let (_proxy, agent) = connect(NAMED, tls, true).await;
        assert_eq!(agent.status.is_connected(), is_connected, "{}", agent.log.text());
    }
}

// The environment says which certificate to trust, and has none for the agent's
#[tokio::test(start_paused = true)]
async fn a_client_certificate_is_added_to_the_environments_tls() {
    const ADDRESS: &str = "10.0.0.1:50051";
    let vars = |name: &str| match name {
        "PROMETHEUS_PROXY_CERT" => Some(CA.to_owned()),
        "PROMETHEUS_PROXY_AUTHORITY" => Some("foo.test.google.fr".to_owned()),
        _ => None,
    };
    let settings = Builder::from_vars(vars).unwrap().path(Path::new("metrics", up));
    let (_proxy, agent) = connect_as(settings.client_certificate(CLIENT.0, CLIENT.1), ADDRESS, true).await;
    agent.assert_connected_to(ADDRESS);
}

/// A certificate signed with its own key, for "prometheus-proxy", and the key. `openssl req -x509` marks one as a CA.
fn self_signed(is_ca: bool, change: impl FnOnce(&mut CertificateParams)) -> (String, String) {
    let mut params = CertificateParams::new(["prometheus-proxy".to_owned()]).unwrap();
    if is_ca {
        params.is_ca = IsCa::Ca(BasicConstraints::Unconstrained);
    }
    change(&mut params);
    let key = KeyPair::generate().unwrap();
    (params.self_signed(&key).unwrap().pem(), key.serialize_pem())
}

// As the docs have it for a proxy on a cloud platform, and as Go's TLS and the JVM's take one
#[tokio::test(start_paused = true)]
async fn a_proxys_certificate_can_be_trusted_itself() {
    const ADDRESS: &str = "10.0.0.1:50051";
    let same = |given: (String, String)| (given.0.clone(), given);
    let expired = |params: &mut CertificateParams| params.not_after = date_time_ymd(2020, 1, 1);
    let server1 =
        [include_str!("../../../testing/certs/server1.pem"), include_str!("../../../testing/certs/server1.key")];
    let [signed, signed_key] = server1.map(str::to_owned);
    for (case, (trusted, (certificate, key)), name, is_connected) in [
        ("as openssl makes it", same(self_signed(true, |_| ())), "prometheus-proxy", true),
        ("not marked as a CA", same(self_signed(false, |_| ())), "prometheus-proxy", true),
        ("signed by a CA that isn't trusted", same((signed, signed_key)), "foo.test.google.fr", true),
        ("another name", same(self_signed(true, |_| ())), "other.example.com", false),
        ("expired", same(self_signed(true, expired)), "prometheus-proxy", false),
        ("expired, and no CA", same(self_signed(false, expired)), "prometheus-proxy", false),
        ("another's", (self_signed(true, |_| ()).0, self_signed(true, |_| ())), "prometheus-proxy", false),
    ] {
        let network = Network::new();
        let config = ServerTlsConfig::new().identity(Identity::from_pem(certificate, key));
        let _proxy = FakeProxy::start_as(&network, ADDRESS, |server| server.tls_config(config).unwrap());
        let tls = Tls::new().ca_certificate(trusted).server_name(name);
        let agent = network.run(serving_metrics().proxy(ADDRESS).tls(tls)).await;
        assert_eq!(agent.status.is_connected(), is_connected, "{case}: {}", agent.log.text());
    }
}

/// Set for a run of this program in which the machine trusts the test CA.
const MACHINE_TRUSTS_CA: &str = "SSL_CERT_FILE";

// A CA given in code is meant to be the only one: any that the machine trusts could vouch for another proxy
#[test]
fn a_ca_given_replaces_the_machines() {
    let ca = concat!(env!("CARGO_MANIFEST_DIR"), "/../testing/certs/ca.pem");
    let this = env::current_exe().unwrap();
    let test = ["--exact", "--ignored", "tests::tls::with_a_machine_that_trusts_the_ca"];
    let output = Command::new(this).args(test).env(MACHINE_TRUSTS_CA, ca).output().unwrap();
    let said = String::from_utf8_lossy(&output.stdout);
    assert!(output.status.success() && said.contains("1 passed"), "{said}");
}

#[tokio::test(start_paused = true)]
#[ignore = "a_ca_given_replaces_the_machines runs it, with an environment of its own"]
async fn with_a_machine_that_trusts_the_ca() {
    assert!(env::var_os(MACHINE_TRUSTS_CA).is_some());
    for (tls, is_connected) in [(Tls::new(), true), (Tls::new().ca_certificate(STRANGER.0), false)] {
        let (_proxy, agent) = connect(NAMED, tls, false).await;
        assert_eq!(agent.status.is_connected(), is_connected, "{}", agent.log.text());
    }
}
