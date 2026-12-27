//! The whole program, run as its container runs it.

use std::{
    env, fs,
    io::{BufRead, BufReader},
    process::{Child, Command, ExitStatus, Stdio},
    sync::mpsc,
    thread,
    time::{Duration, Instant},
};

const WAIT: Duration = Duration::from_secs(5);

/// The program, with only these variables set.
fn vending_machine(variables: &[(&str, &str)]) -> Command {
    let mut command = Command::new(env!("CARGO_BIN_EXE_vending-machine"));
    command.env_clear().envs(variables.iter().copied());
    command
}

/// What the program says as it fails to start with these variables.
fn failure(variables: &[(&str, &str)]) -> String {
    let output = vending_machine(variables).output().unwrap();
    assert!(!output.status.success());
    String::from_utf8(output.stderr).unwrap()
}

#[test]
fn the_machine_sells_without_its_proxy_and_stops_when_told() {
    let mut child =
        vending_machine(&[("SITE", "gym"), ("PROMETHEUS_PROXY", "localhost:1")])
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();
    let (say, said) = mpsc::channel();
    let log = BufReader::new(child.stdout.take().unwrap());
    thread::spawn(move || {
        log.lines().map_while(Result::ok).try_for_each(|l| say.send(l))
    });
    let logs = |text: &str| {
        let deadline = Instant::now() + WAIT;
        while let Ok(line) = said.recv_timeout(deadline - Instant::now()) {
            if line.contains(text) {
                return true;
            }
        }
        false
    };

    let opened = logs("The machine is open");
    let told =
        Command::new("kill").arg("-TERM").arg(child.id().to_string()).status();
    let closed = logs("The machine is closed");
    let ended = exit_status(&mut child);

    assert!(told.unwrap().success());
    assert!(opened && closed, "opened: {opened}, closed: {closed}");
    assert!(ended.is_some_and(|status| status.success()), "{ended:?}");
}

/// How the program ended, or None if it's still running after a wait, when this kills it.
fn exit_status(child: &mut Child) -> Option<ExitStatus> {
    let deadline = Instant::now() + WAIT;
    while Instant::now() < deadline {
        if let Some(status) = child.try_wait().unwrap() {
            return Some(status);
        }
        thread::sleep(Duration::from_millis(50));
    }
    child.kill().unwrap();
    child.wait().unwrap();
    None
}

#[test]
fn a_missing_certificate_is_named() {
    let dir =
        env::temp_dir().join(format!("vending-machine-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    let said = failure(&[
        ("SITE", "gym"),
        ("PROMETHEUS_PROXY", "localhost:1"),
        ("CLIENT_CERT_DIR", dir.to_str().unwrap()),
    ]);
    fs::remove_dir(&dir).unwrap();
    assert!(said.contains(dir.join("client.pem").to_str().unwrap()), "{said}");
}

#[test]
fn a_site_with_no_machine_is_named() {
    let said = failure(&[("SITE", "pool"), ("PROMETHEUS_PROXY", "localhost:1")]);
    assert!(said.contains("pool"), "{said}");
}
