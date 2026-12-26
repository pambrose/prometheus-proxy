//! The program AgentConformanceTest runs the Rust agent in, against a real proxy. The Conformance Suite section of
//! docs/AGENT_PROTOCOL.md gives its arguments and environment.

use std::{env, error::Error, fs, thread, time::Duration};

use prometheus_proxy_agent::{Agent, Metrics, Path, Scrape, SourceError, Tls};
use tokio::signal::unix::{SignalKind, signal};

/// How long the slow path takes, longer than any scrape waits.
const SLOW_COLLECT: Duration = Duration::from_secs(120);
const PROTOBUF: &str = "application/vnd.google.protobuf; proto=io.prometheus.client.MetricFamily; encoding=delimited";

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    tracing_subscriber::fmt().with_ansi(false).init();
    let agent = agent(env::args().skip(1))?;
    let mut terminated = signal(SignalKind::terminate())?;
    agent.run(terminated.recv()).await;
    Ok(())
}

fn agent(mut arguments: impl Iterator<Item = String>) -> Result<Agent, Box<dyn Error>> {
    let mut settings = Agent::from_env()?;
    let (mut paths, mut labels) = (Vec::new(), Vec::new());
    let (mut certificate, mut key) = (None, None);
    while let Some(argument) = arguments.next() {
        let mut value = || arguments.next().ok_or_else(|| format!("{argument} has no value"));
        match argument.as_str() {
            "--name" => settings = settings.name(value()?),
            "--consolidated" => settings = settings.consolidated(true),
            // The agent finds out from the proxy
            "--transport-filter-disabled" => {}
            "--client-cert" => certificate = Some(fs::read(value()?)?),
            "--client-key" => key = Some(fs::read(value()?)?),
            "--label" => labels.push(pair(&value()?)?),
            "--path" => {
                let (path, file) = pair(&value()?)?;
                let body = fs::read(file)?;
                paths.push(Path::new(path, move |_| Ok(Metrics::new("text/plain; version=0.0.4", body.clone()))));
            }
            "--protobuf" => {
                let (path, file) = pair(&value()?)?;
                let body = fs::read(file)?;
                paths.push(Path::new(path, move |scrape| {
                    Ok(if scrape.wants_protobuf() { Metrics::new(PROTOBUF, body.clone()) } else { Metrics::text("") })
                }));
            }
            "--slow" => paths.push(Path::new(value()?, slow)),
            "--failing" => paths.push(Path::new(value()?, failing)),
            "--echo" => paths.push(Path::new(value()?, echo)),
            _ => return Err(format!("there is no {argument}").into()),
        }
    }
    if let (Some(certificate), Some(key)) = (certificate, key) {
        let trusted = env::var("PROMETHEUS_PROXY_CERT")?;
        let name = env::var("PROMETHEUS_PROXY_AUTHORITY")?;
        settings =
            settings.tls(Tls::new().ca_certificate(trusted).server_name(name).client_certificate(certificate, key));
    }
    for path in paths {
        settings = settings.path(labels.iter().fold(path, |path, (name, value)| path.label(name, value)));
    }
    Ok(settings.build()?)
}

/// A name, and what it stands for.
fn pair(given: &str) -> Result<(String, String), String> {
    let (name, value) = given.split_once('=').ok_or_else(|| format!("{given} has no '='"))?;
    Ok((name.to_owned(), value.to_owned()))
}

/// It never asks whether its scrape is over, as a collector that can't be stopped doesn't.
fn slow(_: &Scrape) -> Result<Metrics, SourceError> {
    thread::sleep(SLOW_COLLECT);
    Ok(Metrics::text("slow_metric 1\n"))
}

fn failing(_: &Scrape) -> Result<Metrics, SourceError> {
    panic!("the metrics can't be collected")
}

fn echo(scrape: &Scrape) -> Result<Metrics, SourceError> {
    let escaped = |value: &str| value.replace('\\', r"\\").replace('"', "\\\"").replace('\n', r"\n");
    let mut names = scrape.names();
    names.sort();
    let (accept, names) = (escaped(scrape.accept()), escaped(&names.join(",")));
    Ok(Metrics::text(format!("conformance_request{{accept=\"{accept}\",names=\"{names}\"}} 1\n")))
}
