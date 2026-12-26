//! What the agent logs, as tracing's own subscriber prints it.

use std::{
    io::{self, Write},
    sync::{Arc, Mutex},
};

use tracing::{Level, subscriber::DefaultGuard};
use tracing_subscriber::fmt;

/// The log of the thread that captures it, for as long as it's kept.
pub(crate) struct Log {
    text: Buffer,
    _default: DefaultGuard,
}

#[derive(Clone, Default)]
struct Buffer(Arc<Mutex<Vec<u8>>>);

impl Log {
    pub(crate) fn capture() -> Self {
        Self::capture_from(Level::INFO)
    }

    /// The log's lines of `level` and above, the agent's alone, not its libraries'.
    pub(crate) fn capture_from(level: Level) -> Self {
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
