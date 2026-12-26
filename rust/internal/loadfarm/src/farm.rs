//! The agents running in this process.

use std::{
    collections::HashMap,
    io::{self, BufRead, Write},
    sync::{
        Arc,
        atomic::{AtomicU64, Ordering::Relaxed},
    },
    thread,
    time::{Duration, Instant},
};

use prometheus_proxy_agent::{Agent, Metrics, Path, SourceError};
use rustix::time::{ClockId, clock_gettime};
use tokio::{runtime::Runtime, sync::oneshot, task::JoinHandle};

use crate::{
    command::{Block, Command, reply},
    heap,
};

/// The longest to wait for what the stopped agents ran to end.
const SETTLE_TIMEOUT: Duration = Duration::from_secs(5);
const SETTLE_POLL: Duration = Duration::from_millis(10);
/// How often a source waiting out the delay looks whether its scrape is over: well within the 100 ms the agent gives it
/// to return before its path counts as stuck.
const OVER_POLL: Duration = Duration::from_millis(25);

pub struct Farm {
    proxy: String,
    runtime: Runtime,
    agents: HashMap<usize, Running>,
    /// The series that come before a path's own, which every path with the same number of them shares.
    fillers: HashMap<usize, Arc<str>>,
    /// How many milliseconds each source waits before it answers. Each source has a clone, so its count is theirs too.
    delay: Arc<AtomicU64>,
}

/// An agent, and the block it started in, so a restart starts it again the same way.
struct Running {
    started: Block,
    stop: oneshot::Sender<()>,
    ended: JoinHandle<()>,
}

impl Farm {
    pub fn new(proxy: String) -> io::Result<Self> {
        Ok(Self {
            proxy,
            runtime: Runtime::new()?,
            agents: HashMap::new(),
            fillers: HashMap::new(),
            delay: Arc::default(),
        })
    }

    /// Answers the commands of `input`, one at a time, until quit or the end of them, which is how the farm learns that
    /// the harness has gone. Either way it leaves no agent running.
    pub fn serve(&mut self, input: impl BufRead, mut output: impl Write) -> io::Result<()> {
        writeln!(output, "{}", reply("ready", &Ok(String::new())))?;
        for line in input.lines() {
            let line = line?;
            let Some(verb) = line.split_whitespace().next() else { continue };
            let command = Command::parse(&line);
            let is_last = command == Ok(Command::Quit);
            let outcome = command.and_then(|command| self.run(command));
            writeln!(output, "{}", reply(verb, &outcome))?;
            if is_last {
                return Ok(());
            }
        }
        self.stop_all().map_err(io::Error::other)
    }

    /// Does what a command says, and returns what its reply carries.
    pub fn run(&mut self, command: Command) -> Result<String, String> {
        match command {
            Command::Start(block) => {
                each(block.first..block.first + block.count, |agent| self.start(agent, block))?;
            }
            Command::Stop(agents) => each(agents, |agent| self.stop(agent).map(drop))?,
            Command::Restart(agents) => each(agents, |agent| {
                let started = self.stop(agent)?.ok_or_else(|| format!("agent {agent} isn't running"))?;
                self.start(agent, started)
            })?,
            Command::Delay(delay) => self.delay.store(delay.as_millis() as u64, Relaxed),
            Command::Cpu => return Ok(cpu_nanos().to_string()),
            Command::Held => return Ok(self.held()),
            Command::StopAll | Command::Quit => self.stop_all()?,
        }
        Ok(String::new())
    }

    /// Runs an agent, and doesn't wait for it to connect.
    fn start(&mut self, agent: usize, block: Block) -> Result<(), String> {
        if self.agents.contains_key(&agent) {
            return Err(format!("agent {agent} is already running"));
        }
        let mut settings =
            Agent::builder().name(agent_name(agent)).proxy(&self.proxy).max_concurrent_scrapes(block.concurrency);
        for path in 0..block.paths {
            let source = self.source(block.series, agent, path);
            settings = settings.path(Path::new(path_name(agent, path), move |scrape| {
                source.answer(|| scrape.is_over()).map(Metrics::text)
            }));
        }
        let built = settings.build().map_err(|error| error.to_string())?;
        let (stop, stopped) = oneshot::channel::<()>();
        let ended = self.runtime.spawn(built.run(stopped));
        self.agents.insert(agent, Running { started: block, stop, ended });
        Ok(())
    }

    /// Stops an agent, if it's running, as a program does, and returns what it was once it has ended.
    fn stop(&mut self, agent: usize) -> Result<Option<Block>, String> {
        let Some(Running { started, stop, ended }) = self.agents.remove(&agent) else { return Ok(None) };
        // It fails only if the agent has ended by itself, which it does only by panicking
        let _ = stop.send(());
        self.runtime.block_on(ended).map_err(|error| format!("agent {agent} failed: {error}"))?;
        Ok(Some(started))
    }

    fn stop_all(&mut self) -> Result<(), String> {
        let agents: Vec<_> = self.agents.keys().copied().collect();
        each(agents, |agent| self.stop(agent).map(drop))
    }

    /// How many agents run.
    #[cfg(test)]
    pub fn running(&self) -> usize {
        self.agents.len()
    }

    /// What the agents have in this process, none of which may outlast them: their tasks and those of the libraries
    /// they use, and the sources they were given, which a thread of an agent's that never ended would keep too.
    pub fn tasks(&self) -> usize {
        self.runtime.metrics().num_alive_tasks() + Arc::strong_count(&self.delay) - 1
    }

    /// How many tasks the farm holds, once those of connections that have just closed have ended, and the bytes of its
    /// heap.
    fn held(&self) -> String {
        let deadline = Instant::now() + SETTLE_TIMEOUT;
        while self.tasks() > 0 && Instant::now() < deadline {
            thread::sleep(SETTLE_POLL);
        }
        format!("{} {}", self.tasks(), heap::held())
    }

    /// The source of an agent's path.
    pub fn source(&mut self, series: usize, agent: usize, path: usize) -> Source {
        let filler = self.fillers.entry(series).or_insert_with(|| filler(series).into()).clone();
        let sentinel = format!("load_sentinel{{agent=\"{agent}\",path=\"{path}\"}} 1\n");
        Source { filler, sentinel, delay: self.delay.clone() }
    }
}

/// Runs `action` for each agent, and returns how many failed, and why the first did, once it has run for them all.
fn each(
    agents: impl IntoIterator<Item = usize>,
    mut action: impl FnMut(usize) -> Result<(), String>,
) -> Result<(), String> {
    let outcomes: Vec<_> = agents.into_iter().map(&mut action).collect();
    let count = outcomes.len();
    let failures: Vec<_> = outcomes.into_iter().filter_map(Result::err).collect();
    match failures.first() {
        Some(first) => Err(format!("{} of {count} failed; first: {first}", failures.len())),
        None => Ok(()),
    }
}

/// What answers a path's scrapes: the filler every path of its size has, then the line only this path has, which the
/// harness looks for.
pub struct Source {
    filler: Arc<str>,
    sentinel: String,
    delay: Arc<AtomicU64>,
}

impl Source {
    /// The path's metrics, once the farm's delay has passed, unless the scrape is over before.
    pub fn answer(&self, is_over: impl Fn() -> bool) -> Result<String, SourceError> {
        let ready = Instant::now() + Duration::from_millis(self.delay.load(Relaxed));
        loop {
            let left = ready.saturating_duration_since(Instant::now());
            if left.is_zero() {
                return Ok(format!("{}{}", self.filler, self.sentinel));
            }
            if is_over() {
                return Err("the scrape was over before the delay".into());
            }
            thread::sleep(left.min(OVER_POLL));
        }
    }
}

fn filler(series: usize) -> String {
    let mut text = String::new();
    if series > 0 {
        text += "# TYPE load_filler gauge\n";
    }
    for i in 0..series {
        text += &format!("load_filler{{s=\"{i}\"}} {i}\n");
    }
    text + "# TYPE load_sentinel gauge\n"
}

pub fn agent_name(agent: usize) -> String {
    format!("load-agent-{agent}")
}

pub fn path_name(agent: usize, path: usize) -> String {
    format!("load_a{agent}_p{path}")
}

/// The CPU time this process has used, in nanoseconds.
fn cpu_nanos() -> i64 {
    let used = clock_gettime(ClockId::ProcessCPUTime);
    used.tv_sec * 1_000_000_000 + used.tv_nsec
}
