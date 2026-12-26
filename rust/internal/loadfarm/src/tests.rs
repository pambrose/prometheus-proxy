use std::{
    cell::Cell,
    time::{Duration, Instant},
};

use crate::{
    command::{Block, Command, reply},
    farm::{Farm, agent_name, path_name},
    heap,
};

/// A sample of the farms' protocol, which the harness's own tests, and the Go farm's, read too, so none can come apart
/// from the others.
macro_rules! testdata {
    ($name:literal) => {
        include_str!(concat!("../../../../go/internal/loadfarm/testdata/", $name))
    };
}

/// Nothing listens there, so the agents never connect, and keep trying for as long as they run.
fn farm() -> Farm {
    Farm::new("127.0.0.1:1".to_owned()).unwrap()
}

fn run(farm: &mut Farm, line: &str) -> Result<String, String> {
    farm.run(Command::parse(line).unwrap())
}

#[test]
fn parses_every_command() {
    let parsed: Vec<_> = testdata!("commands.txt").lines().map(|line| Command::parse(line).unwrap()).collect();
    let block = Block { first: 10, count: 5, paths: 20, series: 100, concurrency: 4 };
    assert_eq!(
        parsed,
        [
            Command::Start(block),
            Command::Stop(vec![3, 1, 2]),
            Command::Restart(vec![7]),
            Command::Delay(Duration::from_secs(1)),
            Command::Cpu,
            Command::Held,
            Command::StopAll,
            Command::Quit,
        ]
    );
}

#[test]
fn refuses_a_malformed_command() {
    for (line, why) in [
        ("launch 1", "unknown command"),
        ("start 0 1 2 3 source", "6 arguments"),
        ("start 0 1 1 1 1 http", "in-process"),
        ("start 0 -1 1 1 1 source", "not a count"),
        ("stop", "no agents"),
        ("restart x", "not a count"),
        ("delay", "millis"),
        ("delay -5", "not a count"),
    ] {
        let refused = Command::parse(line).unwrap_err();
        assert!(refused.contains(why), "{line}: {refused:?} doesn't say {why:?}");
    }
}

#[test]
fn replies_as_the_harness_expects() {
    let nothing = || Ok(String::new());
    let replies = [
        reply("ready", &nothing()),
        reply("start", &nothing()),
        reply("cpu", &Ok("2500000000".to_owned())),
        reply("held", &Ok("12 3456".to_owned())),
        reply("restart", &Err("agent 9\nisn't running".to_owned())),
    ];
    assert_eq!(replies.to_vec(), testdata!("replies.txt").lines().collect::<Vec<_>>());
}

#[test]
fn a_source_gives_its_paths_body() {
    let body = testdata!("body.txt");
    assert_eq!(farm().source(3, 7, 2).answer(|| false).unwrap(), body);
    let with_no_filler = &body[body.find("# TYPE load_sentinel").unwrap()..];
    assert_eq!(farm().source(0, 7, 2).answer(|| false).unwrap(), with_no_filler);
}

#[test]
fn agents_and_paths_have_the_names_the_harness_asks_for() {
    assert_eq!(agent_name(12), "load-agent-12");
    assert_eq!(path_name(1, 23), "load_a1_p23");
}

#[test]
fn a_source_waits_out_the_delay() {
    let mut farm = farm();
    let source = farm.source(0, 7, 2);
    run(&mut farm, "delay 60").unwrap();
    let started = Instant::now();
    source.answer(|| false).unwrap();
    let took = started.elapsed();
    assert!((60..5_000).contains(&took.as_millis()), "it took {took:?}");
}

/// A source still waiting 100 ms after its scrape has timed out would have its path refused until it returned.
#[test]
fn a_source_stops_waiting_once_its_scrape_is_over() {
    let mut farm = farm();
    let source = farm.source(0, 7, 2);
    run(&mut farm, "delay 60000").unwrap();
    let asked = Cell::new(0);
    let is_over = || asked.replace(asked.get() + 1) == 2;
    let started = Instant::now();
    source.answer(is_over).unwrap_err();
    assert!(started.elapsed() < Duration::from_secs(5), "it took {:?}", started.elapsed());
}

#[test]
fn starts_stops_and_restarts_agents() {
    let mut farm = farm();
    for (line, problem, running) in [
        ("start 0 5 2 1 1 source", "", 5),
        ("start 4 2 2 1 1 source", "1 of 2 failed; first: agent 4 is already running", 6),
        ("restart 2", "", 6),
        ("restart 9 3", "1 of 2 failed; first: agent 9 isn't running", 6),
        ("stop 9", "", 6),
        ("stop 0 1", "", 4),
        ("restart 0", "agent 0 isn't running", 4),
        ("stopall", "", 0),
    ] {
        let failed = run(&mut farm, line).err().unwrap_or_default();
        assert!(failed.contains(problem) && failed.is_empty() == problem.is_empty(), "{line}: {failed:?}");
        assert_eq!(farm.running(), running, "agents running after {line}");
    }
}

#[test]
fn an_agent_with_a_setting_it_refuses_does_not_start() {
    let mut farm = Farm::new("no proxy".to_owned()).unwrap();
    assert!(run(&mut farm, "start 0 1 1 1 1 source").unwrap_err().contains("no proxy"));
    assert_eq!(farm.running(), 0);
}

#[test]
fn holds_nothing_once_its_agents_stop() {
    let mut farm = farm();
    assert_eq!(farm.tasks(), 0);
    run(&mut farm, "start 0 20 3 10 2 source").unwrap();
    // Each agent, and each source it was given
    assert!(farm.tasks() >= 20 + 20 * 3, "{} with 20 agents running", farm.tasks());
    run(&mut farm, "stopall").unwrap();
    let held = run(&mut farm, "held").unwrap();
    let (tasks, heap) = held.split_once(' ').unwrap();
    assert_eq!(tasks, "0");
    assert!(heap.parse::<usize>().unwrap() > 0);
}

#[test]
fn counts_a_source_that_something_still_has() {
    let mut farm = farm();
    let source = farm.source(0, 7, 2);
    assert_eq!(farm.tasks(), 1);
    drop(source);
    assert_eq!(farm.tasks(), 0);
}

/// The other tests' allocations are in the count too, and are far smaller than these.
#[test]
fn the_heap_is_what_is_allocated_and_not_yet_freed() {
    const LARGE: usize = 256 << 20;
    const OTHERS: usize = 64 << 20;
    let holds = |expected: usize, before: usize| {
        let grown = heap::held().saturating_sub(before);
        assert!(grown.abs_diff(expected) < OTHERS, "it grew {grown}, not about {expected}");
    };
    let before = heap::held();
    let mut allocated = Vec::<u8>::with_capacity(LARGE);
    holds(LARGE, before);
    allocated.reserve_exact(2 * LARGE);
    holds(2 * LARGE, before);
    let zeroed = vec![0_u8; LARGE];
    holds(3 * LARGE, before);
    drop((allocated, zeroed));
    holds(0, before);
}

#[test]
fn serves_until_quit() {
    let mut farm = farm();
    let mut output = Vec::new();
    let commands = "delay 0\n\ncpu\nstop 5\nrestart 5\nlaunch\nstart 0 2 1 0 1 source\nquit\ncpu\n";
    farm.serve(commands.as_bytes(), &mut output).unwrap();
    let output = String::from_utf8(output).unwrap();
    let replies: Vec<_> = output.lines().collect();
    let expected = [
        "LOADFARM ok ready",
        "LOADFARM ok delay",
        "LOADFARM ok cpu ",
        "LOADFARM ok stop",
        "LOADFARM err restart ",
        "LOADFARM err launch unknown command",
        "LOADFARM ok start",
        "LOADFARM ok quit",
    ];
    assert_eq!(replies.len(), expected.len(), "{replies:?}");
    for (reply, start) in replies.iter().zip(expected) {
        assert!(reply.starts_with(start), "{reply:?} doesn't start with {start:?}");
    }
    let cpu: u64 = replies[2].strip_prefix(expected[2]).unwrap().parse().unwrap();
    assert!(cpu > 0);
    assert_eq!(farm.running(), 0);
}

#[test]
fn stops_its_agents_when_its_input_ends() {
    let mut farm = farm();
    let mut output = Vec::new();
    farm.serve("start 0 3 1 0 1 source\n".as_bytes(), &mut output).unwrap();
    assert_eq!(String::from_utf8(output).unwrap(), "LOADFARM ok ready\nLOADFARM ok start\n");
    assert_eq!(farm.running(), 0);
}
