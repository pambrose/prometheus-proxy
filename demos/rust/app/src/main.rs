//! The Rust demo's vending machine (../README.md): a program that listens on no port, and gives Prometheus its metrics
//! through the agent it embeds.

mod machine;
#[cfg(test)]
mod tests;

use std::{
    env,
    error::Error,
    fs,
    path::PathBuf,
    sync::{Arc, atomic::AtomicBool},
    thread,
};

use prometheus_proxy_agent::{Agent, Path};
use signal_hook::consts::{SIGINT, SIGTERM};
use tokio::{runtime, sync::oneshot};
use tracing::Level;

use crate::machine::Machine;

// --8<-- [start:main]
fn main() -> Result<(), Box<dyn Error>> {
    tracing_subscriber::fmt().with_max_level(Level::INFO).init();
    // Set once the machine is told to stop
    let closing = Arc::new(AtomicBool::new(false));
    for signal in [SIGINT, SIGTERM] {
        signal_hook::flag::register(signal, Arc::clone(&closing))?;
    }
    let site = env::var("SITE").map_err(|_| "SITE isn't set")?;
    let (mut machine, metrics) = Machine::new(&site)?;

    // The proxies, the site's token, and the CA to trust, from the environment
    let mut settings = Agent::from_env()?;
    if let Some(dir) = env::var_os("CLIENT_CERT_DIR").map(PathBuf::from) {
        let certificate = read(&dir.join("client.pem"))?;
        settings = settings
            .client_certificate(certificate, read(&dir.join("client.key"))?);
    }
    let path = Path::registry(format!("{site}_machine_metrics"), metrics);
    let agent = settings
        .name(format!("{site}-machine"))
        .path(path.label("site", &site))
        .build()?;

    // The agent has a thread to itself, so nothing else here is async
    let runtime = runtime::Builder::new_current_thread().enable_all().build()?;
    let (stop, stopped) = oneshot::channel::<()>();
    let running = thread::Builder::new()
        .name("prometheus-agent".to_owned())
        .spawn(move || runtime.block_on(agent.run(stopped)))?;

    machine.open(&closing);

    // Has the agent leave the proxy, which drops its path at once
    drop(stop);
    running.join().map_err(|_| "the agent's thread panicked")?;
    Ok(())
}
// --8<-- [end:main]

/// Reads a file, naming it if that fails, as the error alone doesn't.
fn read(file: &std::path::Path) -> Result<Vec<u8>, String> {
    fs::read(file).map_err(|error| format!("{}: {error}", file.display()))
}
