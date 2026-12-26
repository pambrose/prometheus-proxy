//! What the agent logs, as tracing's own subscriber prints it.

use std::{
    io::{self, Write},
    sync::{Arc, LazyLock, Mutex},
    time::Duration,
};

use rustls::{CertificateError, pki_types::UnixTime};
use tracing::{
    Dispatch, Level,
    subscriber::{DefaultGuard, NoSubscriber},
};
use tracing_subscriber::fmt;

use crate::log::last_cause;

/// The log of the thread that captures it, for as long as it's kept.
pub(crate) struct Log {
    text: Buffer,
    _default: DefaultGuard,
}

/// A second subscriber, which takes nothing. While there's only one, tracing asks the thread that first comes to a log line
/// whether it's wanted, for every thread: one that runs another test, and has no subscriber, would turn the line off.
static SPARE: LazyLock<Dispatch> = LazyLock::new(|| Dispatch::new(NoSubscriber::new()));

#[derive(Clone, Default)]
struct Buffer(Arc<Mutex<Vec<u8>>>);

impl Log {
    pub(crate) fn capture() -> Self {
        Self::capture_from(Level::INFO)
    }

    /// The log's lines of `level` and above, the agent's alone, not its libraries'.
    pub(crate) fn capture_from(level: Level) -> Self {
        LazyLock::force(&SPARE);
        let text = Buffer::default();
        let writer = text.clone();
        let subscriber =
            fmt().with_max_level(level).with_ansi(false).without_time().with_writer(move || writer.clone());
        Self { text, _default: tracing::subscriber::set_default(subscriber.finish()) }
    }

    pub(crate) fn text(&self) -> String {
        let text = String::from_utf8(self.text.0.lock().unwrap().clone()).unwrap();
        text.lines().filter(|line| line.contains("prometheus_proxy_agent")).flat_map(|line| [line, "\n"]).collect()
    }

    pub(crate) fn count(&self, text: &str) -> usize {
        self.text().matches(text).count()
    }
}

impl Write for Buffer {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.0.lock().unwrap().write(bytes)
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

// An expired certificate's text has the time it was checked at, which would make each attempt's failure a new one
#[test]
fn a_certificates_problem_is_the_same_whenever_it_is_found() {
    let at = |secs| UnixTime::since_unix_epoch(Duration::from_secs(secs));
    let cause = |error: CertificateError| last_cause(&io::Error::other(rustls::Error::from(error)));
    let expired = |time| cause(CertificateError::ExpiredContext { time: at(time), not_after: at(1) });
    assert_eq!(expired(2), expired(3));
    assert_ne!(expired(2), cause(CertificateError::UnknownIssuer));
}
