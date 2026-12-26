// --8<-- [start:mutual-tls]
use std::{error::Error, fs};

use prometheus_proxy_agent::{Agent, Builder};

/// The settings from the environment, with a certificate for the agent to
/// present to a proxy that asks for one.
fn settings(cert_file: &str, key_file: &str) -> Result<Builder, Box<dyn Error>> {
    let certificate = fs::read(cert_file)?;
    let key = fs::read(key_file)?;
    Ok(Agent::from_env()?.client_certificate(certificate, key))
}
// --8<-- [end:mutual-tls]

#[cfg(test)]
#[test]
fn the_agent_takes_the_certificate() {
    let certs = concat!(env!("CARGO_MANIFEST_DIR"), "/../testing/certs");
    let settings =
        settings(&format!("{certs}/client.pem"), &format!("{certs}/client.key"));
    let path =
        prometheus_proxy_agent::Path::new("metrics", |_| Err("no metrics".into()));
    settings.unwrap().proxy(crate::testing::PROXY).path(path).build().unwrap();
}
