//! The harness's side of the farm: the commands it's sent, and the replies it gives.

use std::time::Duration;

/// One line of the farm's input.
#[derive(Debug, PartialEq)]
pub enum Command {
    Start(Block),
    Stop(Vec<usize>),
    Restart(Vec<usize>),
    /// How long each source waits before it answers, to make slow ones.
    Delay(Duration),
    /// Asks for the CPU time the process has used, in nanoseconds.
    Cpu,
    /// Asks what the farm's agents have left behind, and the bytes its heap holds.
    Held,
    StopAll,
    Quit,
}

/// The agents a start command starts: `count` of them from `first`, each serving the same number of paths, of the same
/// number of series, and running `concurrency` scrapes at once.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Block {
    pub first: usize,
    pub count: usize,
    pub paths: usize,
    pub series: usize,
    pub concurrency: usize,
}

impl Command {
    /// The command `line` holds, or what's wrong with it.
    pub fn parse(line: &str) -> Result<Self, String> {
        let words: Vec<_> = line.split_whitespace().collect();
        match words.as_slice() {
            ["start", block @ ..] => Block::parse(block).map(Self::Start),
            ["stop", agents @ ..] => agents_of(agents).map(Self::Stop),
            ["restart", agents @ ..] => agents_of(agents).map(Self::Restart),
            ["delay", millis] => Ok(Self::Delay(Duration::from_millis(count(millis)? as u64))),
            ["delay", ..] => Err("delay takes millis".to_owned()),
            ["cpu"] => Ok(Self::Cpu),
            ["held"] => Ok(Self::Held),
            ["stopall"] => Ok(Self::StopAll),
            ["quit"] => Ok(Self::Quit),
            _ => Err(format!("unknown command: {line}")),
        }
    }
}

impl Block {
    fn parse(words: &[&str]) -> Result<Self, String> {
        let [first, count_of, paths, series, concurrency, targets] = words else {
            return Err("start takes 6 arguments".to_owned());
        };
        if *targets != "source" {
            return Err(format!("a Rust agent's paths are in-process sources, not {targets}"));
        }
        Ok(Self {
            first: count(first)?,
            count: count(count_of)?,
            paths: count(paths)?,
            series: count(series)?,
            concurrency: count(concurrency)?,
        })
    }
}

fn agents_of(words: &[&str]) -> Result<Vec<usize>, String> {
    if words.is_empty() { Err("no agents given".to_owned()) } else { words.iter().map(|word| count(word)).collect() }
}

fn count(word: &str) -> Result<usize, String> {
    word.parse().map_err(|_| format!("not a count: {word}"))
}

/// The line that answers the command `verb`: with what it asked for, if anything, or why it failed.
pub fn reply(verb: &str, outcome: &Result<String, String>) -> String {
    let (word, detail) = match outcome {
        Ok(detail) => ("ok", detail.clone()),
        Err(why) => ("err", why.replace('\n', " ")),
    };
    format!("LOADFARM {word} {verb} {detail}").trim_end().to_owned()
}
