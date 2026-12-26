// --8<-- [start:optional]
use prometheus_proxy_agent::Builder;
use tracing::{error, info};

/// Runs the agent until the program ends, where there's a proxy and the
/// settings work. The program goes on either way.
fn start_agent(settings: Builder) {
    if !settings.names_proxy() {
        info!("No proxy is set, so the Prometheus agent stays off");
        return;
    }
    match settings.build() {
        Ok(agent) => {
            tokio::spawn(agent.run(std::future::pending::<()>()));
        }
        Err(error) => error!(%error, "The Prometheus agent stays off"),
    }
}
// --8<-- [end:optional]

#[cfg(test)]
#[tokio::test]
async fn a_program_goes_on_without_an_agent() {
    start_agent(prometheus_proxy_agent::Agent::builder());
    start_agent(crate::testing::settings()); // With no path to serve
}
