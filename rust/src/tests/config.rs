use std::time::Duration;

use base64::prelude::*;

use super::{log::Log, proxy::up, tls::CA, *};
use crate::{
    Tls,
    config::{Builder, labels_json, path_problem},
};

fn valid() -> Builder {
    Agent::builder().name("orders").proxy("proxy.example.com").path(Path::new("orders_metrics", up))
}

fn with_proxy(proxy: &str) -> Builder {
    Agent::builder().path(Path::new("orders_metrics", up)).proxy(proxy)
}

fn problem_of(builder: Builder) -> String {
    builder.build().expect_err("the settings were taken").to_string()
}

#[test]
fn endpoints_are_taken_as_the_jvm_agent_does() {
    for (given, want) in [
        ("proxy.example.com", "proxy.example.com:50051"),
        ("proxy.example.com:443", "proxy.example.com:443"),
        (" proxy.example.com:443 ", "proxy.example.com:443"),
        ("https://proxy.example.com:50440", "proxy.example.com:50440"),
        ("HTTP://proxy.example.com", "proxy.example.com:50051"),
        // A Compose service's name
        ("my_proxy:50051", "my_proxy:50051"),
        ("10.0.0.1:50051", "10.0.0.1:50051"),
        ("[::1]:50052", "[::1]:50052"),
        ("[::1]", "[::1]:50051"),
        ("::1", "[::1]:50051"),
    ] {
        let agent = with_proxy(given).build().unwrap_or_else(|error| panic!("{given:?}: {error}"));
        assert_eq!(agent.status().proxy_endpoint(), want, "{given:?}");
    }
}

#[test]
fn a_setting_that_cannot_work_is_refused() {
    let path = |name: &str| Agent::builder().proxy("host").path(Path::new(name, up));
    for (name, builder, want) in [
        ("no proxy", Agent::builder().path(Path::new("m", up)), "no proxy"),
        ("blank proxy", with_proxy(" "), "no host"),
        ("port not a number", with_proxy("host:http"), "port that isn't"),
        ("port out of range", with_proxy("host:65536"), "port that isn't"),
        ("port zero", with_proxy("host:0"), "port that isn't"),
        ("no host", with_proxy(":50051"), "no host"),
        ("path after a host", with_proxy("host/path:50051"), r#""host/path:50051""#),
        ("user before a host", with_proxy("user@host:50051"), r#""user@host:50051""#),
        ("space in a host", with_proxy("a host"), r#""a host""#),
        ("text after brackets", with_proxy("[::1]50051"), r#""[::1]50051""#),
        ("no closing bracket", with_proxy("[::1"), r#""[::1""#),
        ("not an address", with_proxy("a:b:c"), r#""a:b:c""#),
        ("second proxy", with_proxy("host").proxy("host:"), r#""host:""#),
        ("no path", Agent::builder().proxy("host"), "no path"),
        ("path given twice", valid().path(Path::new("/orders_metrics", up)), r#""orders_metrics" is given twice"#),
        ("path of two segments", path("a/b"), "one segment"),
        ("label name", valid().path(Path::new("m", up).label("a-b", "c")), r#"label name "a-b""#),
        ("token with a line", valid().token("secret\n1"), "token"),
        ("no timeout", valid().scrape_timeout(Duration::ZERO), "scrape_timeout"),
        ("no scrapes", valid().max_concurrent_scrapes(0), "max_concurrent_scrapes"),
        ("CA certificate", valid().tls(Tls::new().ca_certificate("secret")), "CA certificate"),
        ("client certificate", valid().tls(Tls::new().client_certificate("secret", "secret")), "client certificate"),
        ("client certificate alone", valid().client_certificate("secret", "secret"), "client certificate"),
        ("server name", valid().tls(Tls::new().server_name("a b")), r#"server name "a b""#),
    ] {
        let problem = problem_of(builder);
        assert!(problem.contains(want), "{name}: got {problem:?}, want it to name {want:?}");
        assert!(!problem.contains("secret"), "{name}: the error shows a secret: {problem}");
    }
}

#[test]
fn every_problem_is_reported_at_once() {
    let problem = problem_of(Agent::builder().path(Path::new("a/b", up).label("1", "")).max_concurrent_scrapes(0));
    for want in ["no proxy", "one segment", "label name", "max_concurrent_scrapes"] {
        assert!(problem.contains(want), "got {problem:?}, want it to name {want:?}");
    }
}

#[test]
fn paths_the_proxy_would_refuse() {
    for path in ["metrics", "app.metrics", "métriques", "a-b_c~d", "...", "a%20b", "a;b"] {
        assert_eq!(path_problem(path), None, "{path:?}");
    }
    for path in [
        "",
        "a/b",
        r"a\b",
        "a%2Fb",
        "a%5cb",
        ".",
        "..",
        "%2e.",
        "%2E%2e",
        "..;x",
        "a b",
        "a\u{a0}b",
        "a\nb",
        "a\u{7f}b",
        "a?b",
        "a#b",
        "a\u{202e}b",
        "a\u{2028}b",
        "a\u{e0041}b",
    ] {
        assert!(path_problem(path).is_some(), "{path:?} was taken");
    }
}

#[test]
fn labels_are_sent_as_json() {
    let labels = [("team", "a \"b\" é\\\n\u{1}"), ("env", "prod")];
    let labels = labels.map(|(name, value)| (name.to_owned(), value.to_owned())).into();
    assert_eq!(labels_json(&labels), r#"{"env":"prod","team":"a \"b\" é\\\u000a\u0001"}"#);
    assert_eq!(labels_json(&Default::default()), "{}");
}

#[test]
fn the_defaults() {
    let agent = with_proxy("host").build().unwrap();
    let settings = &agent.settings;
    let host = gethostname::gethostname().to_string_lossy().into_owned();
    assert_eq!(settings.name, format!("Unnamed-{host}"));
    assert_eq!(settings.host_name, host);
    assert_eq!((settings.scrape_timeout, settings.max_concurrent_scrapes), (Duration::from_secs(15), 4));
    assert_ne!(settings.launch_id, with_proxy("host").build().unwrap().settings.launch_id);
}

// So that no library's own log line shows it
#[test]
fn the_tokens_header_is_marked_as_a_secret() {
    assert!(valid().token("secret").build().unwrap().settings.token.unwrap().is_sensitive());
}

// The JVM agent warns of it too
#[test]
fn a_token_without_tls_is_warned_of() {
    for (name, builder, warned) in [
        ("token", valid().token("secret"), true),
        ("token and TLS", valid().token("secret").tls(Tls::new()), false),
        ("no token", valid(), false),
    ] {
        let log = Log::capture();
        builder.build().unwrap();
        assert_eq!(log.text().contains("WARN"), warned, "{name}: {}", log.text());
        assert!(!log.text().contains("secret"), "{name}: the log has the token: {}", log.text());
    }
}

// The scheme is dropped, and sets nothing up
#[test]
fn https_without_tls_is_warned_of() {
    for (name, builder, warned) in [
        ("https", valid().proxy("HTTPS://two.example.com:443"), true),
        ("https and TLS", valid().proxy("https://two.example.com:443").tls(Tls::new()), false),
        ("http", valid().proxy("http://two.example.com:443"), false),
    ] {
        let log = Log::capture();
        builder.build().unwrap();
        let said = log.text().contains(r#"given with https://, but the agent has no TLS"#)
            && log.text().contains(r#"proxy="two.example.com:443""#);
        assert_eq!(said, warned, "{name}: {}", log.text());
        assert_eq!(log.count("WARN"), usize::from(warned), "{name}: {}", log.text());
    }
}

#[test]
fn debugging_shows_no_secret() {
    let tls = Tls::new().client_certificate("secret", "secret");
    let shown = format!("{:?}", valid().token("secret").tls(tls));
    assert!(shown.contains("orders_metrics") && !shown.contains("secret"), "{shown}");
}

fn from_vars(vars: &[(&str, &str)]) -> Result<Builder, Error> {
    Builder::from_vars(|name| vars.iter().find(|(given, _)| *given == name).map(|(_, value)| value.to_string()))
}

#[test]
fn settings_from_the_environment() {
    let encoded = BASE64_STANDARD.encode(CA);
    let wrapped = format!("{}\n {}\n", &encoded[..76], &encoded[76..]);
    // As the TLS guide has it, for a field that takes one line
    let one_line = CA.trim().replace('\n', r"\n");
    // Text before the certificate, such as openssl pkcs12 writes, and a space a template left
    let (explained, spaced) = (format!("Bag Attributes\n    localKeyID: 01\n{CA}"), format!(" {CA}"));
    let encoded_spaced = BASE64_STANDARD.encode(&spaced);
    // The quotes an env file had around it, which docker run --env-file keeps
    let (quoted, quoted_line) = (format!("\"{encoded}\"\n"), format!(" '{one_line}'"));
    for (form, cert) in [
        ("PEM", CA),
        ("base64", &encoded),
        ("wrapped base64", &wrapped),
        ("PEM on one line", &one_line),
        ("PEM after other text", &explained),
        ("PEM after a space", &spaced),
        ("base64 of PEM after a space", &encoded_spaced),
        ("base64 in quotes", &quoted),
        ("PEM on one line in quotes", &quoted_line),
    ] {
        let vars = [
            ("PROMETHEUS_PROXY", " one.example.com:50051, two.example.com ,"),
            ("PROMETHEUS_AGENT_TOKEN", " secret\n"),
            ("PROMETHEUS_PROXY_CERT", cert),
        ];
        let builder = from_vars(&vars).unwrap_or_else(|error| panic!("{form}: {error}"));
        assert!(builder.names_proxy());
        assert_eq!(builder.proxies, ["one.example.com:50051", "two.example.com"], "{form}");
        assert_eq!(builder.token.as_ref().unwrap().text(), "secret", "{form}");
        // As the JVM agent's fromEnvironment() has it, the name the docs' certificate is issued to
        let tls = builder.tls.as_ref().unwrap();
        assert_eq!(tls.name(), Some("prometheus-proxy"), "{form}");
        let trusted: Vec<_> = tls.trusted().iter().map(|pem| pem.trim_ascii()).collect();
        assert_eq!(trusted, [CA.trim().as_bytes()], "{form}: it doesn't trust the certificate, and that one alone");
        builder.path(Path::new("m", up)).build().unwrap_or_else(|error| panic!("{form}: {error}"));

        let named = from_vars(&[vars[2], ("PROMETHEUS_PROXY_AUTHORITY", " proxy.example.com ")]).unwrap();
        assert_eq!(named.tls.unwrap().name(), Some("proxy.example.com"), "{form}");
    }
}

#[test]
fn an_environment_with_nothing_set() {
    let blank = [("PROMETHEUS_PROXY", " , "), ("PROMETHEUS_AGENT_TOKEN", " "), ("PROMETHEUS_PROXY_CERT", "")];
    for vars in [&blank[..], &[("PROMETHEUS_PROXY_AUTHORITY", "names-nothing-without-a-certificate")]] {
        let builder = from_vars(vars).unwrap();
        assert!(!builder.names_proxy() && builder.token.is_none() && builder.tls.is_none(), "{vars:?}: {builder:?}");
    }
}

#[test]
fn a_certificate_in_the_environment_that_cannot_be_read() {
    let garbage = BASE64_STANDARD.encode("not a certificate");
    for cert in ["not a certificate", &garbage] {
        let problem = from_vars(&[("PROMETHEUS_PROXY_CERT", cert)]).unwrap_err().to_string();
        assert!(problem.contains("PROMETHEUS_PROXY_CERT"), "{problem}");
        assert!(
            !problem.contains("not a certificate") && !problem.contains(cert),
            "the error shows the value: {problem}"
        );
    }
}

#[test]
fn a_blank_proxy_names_none() {
    for (proxies, names_one) in [(&[""][..], false), (&[" ", ""], false), (&["", "proxy.example.com"], true)] {
        let settings = proxies.iter().fold(Agent::builder(), |settings, proxy| settings.proxy(*proxy));
        assert_eq!(settings.names_proxy(), names_one, "{proxies:?}");
    }
}
