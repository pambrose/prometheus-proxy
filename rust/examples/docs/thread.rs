// --8<-- [start:thread]
use std::{io, thread};

use prometheus_proxy_agent::Agent;
use tokio::runtime;

/// Runs the agent on a thread of its own until the program ends, for a program
/// that doesn't use tokio.
fn run_on_thread(agent: Agent) -> io::Result<()> {
    let runtime = runtime::Builder::new_current_thread().enable_all().build()?;
    let run = move || runtime.block_on(agent.run(std::future::pending::<()>()));
    thread::Builder::new().name("prometheus-agent".to_owned()).spawn(run)?;
    Ok(())
}
// --8<-- [end:thread]

#[cfg(test)]
#[test]
fn a_program_without_tokio_runs_the_agent() {
    run_on_thread(crate::testing::agent()).unwrap();
}
