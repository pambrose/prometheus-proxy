//! What goes in the agent's log.

use std::{error::Error, fmt, iter::successors};

/// The most of a text from the proxy that goes in a log line.
const MAX_SHOWN: usize = 256;

/// `text`, which came from the proxy, cut to what a log line needs.
pub(crate) fn shown(text: &str) -> Shown {
    if text.len() <= MAX_SHOWN {
        return Shown(text.to_owned());
    }
    let end = (0..=MAX_SHOWN).rev().find(|end| text.is_char_boundary(*end)).unwrap_or_default();
    Shown(format!("{}...", &text[..end]))
}

/// Text that can be logged only as a `Debug` value, which escapes it, so it can't forge a line.
pub(crate) struct Shown(String);

impl fmt::Debug for Shown {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        self.0.fmt(f)
    }
}

/// What went wrong, with its causes, which an error's own text leaves out.
pub(crate) fn describe(error: &(dyn Error + 'static)) -> String {
    with_causes(error.to_string(), error.source())
}

/// `text` with `cause` and its own causes. One the text before it gives isn't given again.
pub(crate) fn with_causes(mut text: String, cause: Option<&(dyn Error + 'static)>) -> String {
    for error in successors(cause, |&error| error.source()) {
        let said = error.to_string();
        if !text.contains(&said) {
            text = format!("{text}: {said}");
        }
    }
    text
}

/// Logs an event at WARN if `$is_news`, and at DEBUG if it isn't.
macro_rules! warn_if {
    ($is_news:expr, $($event:tt)+) => {
        if $is_news { warn!($($event)+) } else { debug!($($event)+) }
    };
}
pub(crate) use warn_if;
