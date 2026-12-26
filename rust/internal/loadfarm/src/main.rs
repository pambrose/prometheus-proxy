//! The program the load harness runs the Rust agent in (`make load-tests LOAD_AGENT=rust`): many agents in one process,
//! all connecting to the proxy its argument names, which it starts and stops as the commands on its stdin say. It takes
//! the place of the JVM's farm, `AgentFarm.kt`, and speaks its protocol, `FarmCommand.kt`'s. The files in the Go farm's
//! `testdata`, which every side's tests read, hold them all to the same commands, replies, and scrape bodies.

mod command;
mod farm;
#[allow(unsafe_code)]
mod heap;
#[cfg(test)]
mod tests;

use std::{env, error::Error, io, process};

use tracing_subscriber::filter::LevelFilter;

use farm::Farm;

fn main() -> Result<(), Box<dyn Error>> {
    let mut arguments = env::args().skip(1);
    let (Some(proxy), None) = (arguments.next(), arguments.next()) else {
        eprintln!("usage: loadfarm <proxy host:port>");
        process::exit(2);
    };
    // Never stdout, where the farm answers its commands
    tracing_subscriber::fmt().with_writer(io::stderr).with_ansi(false).with_max_level(LevelFilter::WARN).init();
    Farm::new(proxy)?.serve(io::stdin().lock(), io::stdout())?;
    Ok(())
}
