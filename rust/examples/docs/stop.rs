use std::error::Error;

use prometheus_proxy_agent::Agent;

async fn run_during_the_work(agent: Agent) -> Result<(), Box<dyn Error>> {
    // --8<-- [start:stop]
    // Completes once `stop` is dropped, or sent a value
    let (stop, stopped) = tokio::sync::oneshot::channel::<()>();
    let running = tokio::spawn(agent.run(stopped));

    work().await;

    drop(stop);
    running.await?; // Until the agent has left the proxy
    // --8<-- [end:stop]
    Ok(())
}

async fn work() {}

#[cfg(test)]
#[tokio::test]
async fn the_agent_stops_once_the_work_is_done() {
    run_during_the_work(crate::testing::agent()).await.unwrap();
}
