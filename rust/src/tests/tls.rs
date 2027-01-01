//! The agent over TLS, by real handshakes with a proxy that has the repository's test certificates.

use std::{env, process::Command, sync::Arc};

use rcgen::{
    BasicConstraints, CertificateParams, DnType, ExtendedKeyUsagePurpose, IsCa, Issuer, KeyPair, SanType, date_time_ymd,
};
use rustls::{
    RootCertStore, ServerConfig,
    pki_types::{CertificateDer, PrivateKeyDer, pem::PemObject},
    server::WebPkiClientVerifier,
};

use super::{
    Path, Tls,
    proxy::{FIRST, FakeProxy, Network, Running, serving_metrics, up},
};
use crate::{
    Builder,
    tls::{H2, provider},
};

/// A host the proxy's certificate names, and the CA that signed it.
const NAMED: &str = "foo.test.google.fr:50051";
pub(super) const CA: &str = include_str!("../../../testing/certs/ca.pem");
/// The proxy's certificate, and its key.
pub(super) const SERVER: (&str, &str) =
    (include_str!("../../../testing/certs/server1.pem"), include_str!("../../../testing/certs/server1.key"));
const CLIENT: (&str, &str) =
    (include_str!("../../../testing/certs/client.pem"), include_str!("../../../testing/certs/client.key"));
/// A client certificate of another CA's.
const STRANGER: (&str, &str) = (
    include_str!("../../../testing/certs/other-ca-client.pem"),
    include_str!("../../../testing/certs/other-ca-client.key"),
);

/// An agent that connects to the proxy at `address` with `tls`, which asks for a client certificate if `mutual`.
async fn connect(address: &str, tls: Tls, mutual: bool) -> (FakeProxy, Running) {
    connect_as(SERVER, serving_metrics().tls(tls), address, mutual).await
}

async fn connect_as(certificate: (&str, &str), settings: Builder, address: &str, mutual: bool) -> (FakeProxy, Running) {
    let network = Network::new();
    let proxy = FakeProxy::start(&network, address).over_tls(address, server_tls(certificate, mutual));
    let agent = network.run(settings.proxy(address)).await;
    (proxy, agent)
}

/// TLS for a proxy that has this certificate and key, and asks for a client certificate if `mutual`.
pub(super) fn server_tls((certificate, key): (&str, &str), mutual: bool) -> ServerConfig {
    let certificates =
        |pem: &str| CertificateDer::pem_slice_iter(pem.as_bytes()).map(Result::unwrap).collect::<Vec<_>>();
    let builder =
        ServerConfig::builder_with_provider(provider()).with_safe_default_protocol_versions().expect("it has some");
    let builder = if mutual {
        let mut roots = RootCertStore::empty();
        roots.add_parsable_certificates(certificates(CA));
        let verifier = WebPkiClientVerifier::builder_with_provider(Arc::new(roots), provider()).build();
        builder.with_client_cert_verifier(verifier.unwrap())
    } else {
        builder.with_no_client_auth()
    };
    let key = PrivateKeyDer::from_pem_slice(key.as_bytes()).unwrap();
    let mut config = builder.with_single_cert(certificates(certificate), key).unwrap();
    config.alpn_protocols.push(H2.to_vec());
    config
}

fn trusting_ca() -> Tls {
    Tls::new().ca_certificate(CA)
}

#[tokio::test(start_paused = true)]
async fn the_proxys_certificate_has_to_name_its_host() {
    for (address, tls, origin) in [
        (NAMED, trusting_ca(), Some("https://foo.test.google.fr:50051")),
        // A reverse proxy can choose by the name where a call goes
        (FIRST, trusting_ca().server_name("foo.test.google.fr"), Some("https://foo.test.google.fr")),
        ("192.168.1.3:50051", trusting_ca(), Some("https://192.168.1.3:50051")),
        (FIRST, trusting_ca(), None),
        (NAMED, trusting_ca().server_name("other.example.com"), None),
    ] {
        let (proxy, agent) = connect(address, tls, false).await;
        assert_eq!(proxy.state().origin.as_deref(), origin, "{address}: {}", agent.log.text());
        assert_eq!(agent.status.is_connected(), origin.is_some(), "{address}");
        assert_eq!(agent.log.count("certificate not valid for name"), usize::from(origin.is_none()), "{address}");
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

// Such as a web server. One that takes only HTTP/1.1 fails the handshake, and one may not say what it takes
#[tokio::test(start_paused = true)]
async fn a_server_that_does_not_take_http2_is_not_a_proxy() {
    for (takes, said) in [(vec![b"http/1.1".to_vec()], "NoApplicationProtocol"), (vec![], "didn't agree on HTTP/2")] {
        let mut tls = server_tls(SERVER, false);
        tls.alpn_protocols = takes;
        let network = Network::new();
        let proxy = FakeProxy::start(&network, NAMED).over_tls(NAMED, tls);
        let agent = network.run(serving_metrics().proxy(NAMED).tls(trusting_ca())).await;
        assert_eq!((proxy.state().origin.as_deref(), agent.log.count(said)), (None, 1), "{}", agent.log.text());
    }
}

// The environment says which certificate to trust, and has none for the agent's
#[tokio::test(start_paused = true)]
async fn a_client_certificate_is_added_to_the_environments_tls() {
    let vars = |name: &str| match name {
        "PROMETHEUS_PROXY_CERT" => Some(CA.to_owned()),
        "PROMETHEUS_PROXY_AUTHORITY" => Some("foo.test.google.fr".to_owned()),
        _ => None,
    };
    let settings = Builder::from_vars(vars).unwrap().path(Path::new("metrics", up));
    let (_proxy, agent) = connect_as(SERVER, settings.client_certificate(CLIENT.0, CLIENT.1), FIRST, true).await;
    agent.assert_connected_to(FIRST);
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
    let same = |given: (String, String)| (given.0.clone(), given);
    let expired = |params: &mut CertificateParams| params.not_after = date_time_ymd(2020, 1, 1);
    let signed = (SERVER.0.to_owned(), SERVER.1.to_owned());
    for (case, (trusted, (certificate, key)), name, is_connected) in [
        ("as openssl makes it", same(self_signed(true, |_| ())), "prometheus-proxy", true),
        ("not marked as a CA", same(self_signed(false, |_| ())), "prometheus-proxy", true),
        ("signed by a CA that isn't trusted", same(signed), "foo.test.google.fr", true),
        ("another name", same(self_signed(true, |_| ())), "other.example.com", false),
        ("expired", same(self_signed(true, expired)), "prometheus-proxy", false),
        ("expired, and no CA", same(self_signed(false, expired)), "prometheus-proxy", false),
        ("another's", (self_signed(true, |_| ()).0, self_signed(true, |_| ())), "prometheus-proxy", false),
    ] {
        let settings = serving_metrics().tls(Tls::new().ca_certificate(trusted).server_name(name));
        let (_proxy, agent) = connect_as((&certificate, &key), settings, FIRST, false).await;
        assert_eq!(agent.status.is_connected(), is_connected, "{case}: {}", agent.log.text());
    }
}

// Such as one a proxy goes on sending after it has expired, or one that is another kind of certificate's
#[tokio::test(start_paused = true)]
async fn what_comes_with_a_trusted_certificate_need_not_be_good() {
    let expired = |params: &mut CertificateParams| params.not_after = date_time_ymd(2020, 1, 1);
    let not_yet = |params: &mut CertificateParams| params.not_before = date_time_ymd(2200, 1, 1);
    let for_clients =
        |params: &mut CertificateParams| params.extended_key_usages = vec![ExtendedKeyUsagePurpose::ClientAuth];
    type Change = fn(&mut CertificateParams);
    for (case, issuer, own, name, is_connected) in [
        ("an expired issuer", expired as Change, (|_| ()) as Change, "prometheus-proxy", true),
        ("one not yet valid", not_yet, |_| (), "prometheus-proxy", true),
        ("one for clients", for_clients, |_| (), "prometheus-proxy", true),
        ("another name", expired, |_| (), "other.example.com", false),
        ("expired itself", |_| (), expired, "prometheus-proxy", false),
    ] {
        let ([trusted, issuers], key) = issued(issuer, own);
        let chain = trusted.clone() + &issuers;
        let settings = serving_metrics().tls(Tls::new().ca_certificate(trusted).server_name(name));
        let (_proxy, agent) = connect_as((&chain, &key), settings, FIRST, false).await;
        assert_eq!(agent.status.is_connected(), is_connected, "{case}: {}", agent.log.text());

        // What it's worth to an agent that doesn't trust it itself
        let stranger = serving_metrics().tls(Tls::new().ca_certificate(CA).server_name(name));
        let (_proxy, agent) = connect_as((&chain, &key), stranger, FIRST, false).await;
        assert!(!agent.status.is_connected(), "{case}");
    }
}

// As when the issuer has been renewed since, and the agent trusts it too
#[tokio::test(start_paused = true)]
async fn a_trusted_certificate_need_not_be_from_the_other_one_trusted() {
    let ([certificate, _], key) = issued(|_| (), |_| ());
    let renewed = issuer(ISSUER).self_signed(&KeyPair::generate().unwrap()).unwrap().pem();
    let tls = Tls::new().ca_certificate(certificate.clone() + &renewed).server_name("prometheus-proxy");
    let (_proxy, agent) = connect_as((&certificate, &key), serving_metrics().tls(tls), FIRST, false).await;
    agent.assert_connected_to(FIRST);
}

// One the agent doesn't trust itself needs what comes with it, up to an issuer the agent does trust
#[tokio::test(start_paused = true)]
async fn a_certificate_can_be_an_intermediate_issuers() {
    let [root_key, middle_key, key] = [(); 3].map(|()| KeyPair::generate().unwrap());
    let root = issuer("The root");
    let trusted = root.self_signed(&root_key).unwrap().pem();
    let middle = issuer("Between");
    let sent_with = middle.signed_by(&middle_key, &Issuer::new(root, root_key)).unwrap().pem();
    let own = CertificateParams::new(["prometheus-proxy".to_owned()]).unwrap();
    let own = own.signed_by(&key, &Issuer::new(middle, middle_key)).unwrap().pem();
    for (chain, is_connected) in [(own.clone() + &sent_with, true), (own, false)] {
        let settings =
            serving_metrics().tls(Tls::new().ca_certificate(trusted.as_str()).server_name("prometheus-proxy"));
        let (_proxy, agent) = connect_as((&chain, &key.serialize_pem()), settings, FIRST, false).await;
        assert_eq!(agent.status.is_connected(), is_connected, "{}", agent.log.text());
    }
}

const ISSUER: &str = "An issuer";

/// What a CA of this name has in its certificate.
fn issuer(name: &str) -> CertificateParams {
    let mut params = CertificateParams::new([]).unwrap();
    params.is_ca = IsCa::Ca(BasicConstraints::Unconstrained);
    params.distinguished_name.push(DnType::CommonName, name);
    params
}

/// A certificate for "prometheus-proxy" and that of its issuer, [`ISSUER`], each made with a change, and the first's key.
fn issued(change: fn(&mut CertificateParams), own: fn(&mut CertificateParams)) -> ([String; 2], String) {
    let mut ca = issuer(ISSUER);
    change(&mut ca);
    let ca_key = KeyPair::generate().unwrap();
    let ca_pem = ca.self_signed(&ca_key).unwrap().pem();
    let mut params = CertificateParams::new(["prometheus-proxy".to_owned()]).unwrap();
    own(&mut params);
    let key = KeyPair::generate().unwrap();
    let certificate = params.signed_by(&key, &Issuer::new(ca, ca_key)).unwrap();
    ([certificate.pem(), ca_pem], key.serialize_pem())
}

// The address has brackets where a call goes, but not in the certificate
#[tokio::test(start_paused = true)]
async fn the_name_can_be_an_ipv6_address() {
    let ipv6 = |params: &mut CertificateParams| {
        params.subject_alt_names = vec![SanType::IpAddress("fd00::1".parse().unwrap())];
    };
    let (certificate, key) = self_signed(false, ipv6);
    let tls = Tls::new().ca_certificate(certificate.as_str()).server_name("fd00::1");
    let (proxy, _agent) = connect_as((&certificate, &key), serving_metrics().tls(tls), FIRST, false).await;
    assert_eq!(proxy.state().origin.as_deref(), Some("https://[fd00::1]"));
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
