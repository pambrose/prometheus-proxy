// --8<-- [start:worker]
use std::error::Error;

use prometheus_client::{metrics::counter::Counter, registry::Registry};
use prometheus_proxy_agent::{Agent, Path};

/// A worker with no HTTP server: for each scrape, the agent reads the registry
/// in the program.
#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    // Shows the agent's log lines, which it writes with tracing
    tracing_subscriber::fmt::init();

    let mut registry = Registry::default();
    let jobs: Counter = Counter::default();
    registry.register("jobs", "The jobs done", jobs.clone());

    // The proxy, from PROMETHEUS_PROXY, and how to reach it
    let agent = Agent::from_env()?
        .name("worker")
        .path(Path::registry("worker_metrics", registry))
        .build()?;
    // Until the program ends
    tokio::spawn(agent.run(std::future::pending::<()>()));

    work(&jobs).await;
    Ok(())
}
// --8<-- [end:worker]

async fn work(jobs: &Counter) {
    jobs.inc();
}

#[cfg(test)]
mod tests {
    use std::{env, process::Command};

    #[test]
    fn the_worker_starts_its_agent() {
        let test = ["--exact", "--ignored", "worker::tests::with_a_proxy_set"];
        let output = Command::new(env::current_exe().unwrap())
            .args(test)
            .env("PROMETHEUS_PROXY", crate::testing::PROXY)
            .output()
            .unwrap();
        let said = String::from_utf8_lossy(&output.stdout);
        assert!(output.status.success() && said.contains("1 passed"), "{said}");
    }

    #[test]
    #[ignore = "the_worker_starts_its_agent runs it, with an environment of its own"]
    fn with_a_proxy_set() {
        super::main().unwrap();
    }
}
