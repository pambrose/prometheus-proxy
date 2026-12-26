//! Runs a scrape: calls its path's source, in this process, and makes the result of what it gives.

use std::{
    any::Any,
    error, fmt,
    panic::{AssertUnwindSafe, catch_unwind},
    sync::{
        Arc, Mutex, PoisonError, Weak,
        atomic::{AtomicBool, Ordering::SeqCst},
    },
    time::Duration,
};

use tokio::{
    runtime::Handle,
    time::{Instant, timeout, timeout_at},
};
use tracing::warn;

use crate::{
    Agent,
    config::Settings,
    dial::on_own_thread,
    log::{describe, shown},
    pb::{ScrapeRequest, duration_of},
    result::ScrapeResult,
};

/// The largest body a source may give, which is what a proxy at its defaults takes.
pub(crate) const MAX_BODY_SIZE: usize = 10 * 1024 * 1024;
/// How long a source whose scrape has timed out may take to return before its path counts as stuck.
pub(crate) const SOURCE_STOP_TIME: Duration = Duration::from_millis(100);
/// What the proxy shows as a path's target, as it does for the JVM agent's in-process metrics.
pub(crate) const IN_PROCESS: &str = "in-process";
/// The content type of metrics that name none.
const DEFAULT_CONTENT_TYPE: &str = "text/plain; version=0.0.4; charset=utf-8";

/// Why a source has no metrics to give. Any error converts to one, with `?` or `into()`, as does a string.
///
/// The agent logs it, and tells the proxy only that the source failed.
pub type SourceError = Box<dyn error::Error + Send + Sync>;

pub(crate) type Source = Arc<dyn Fn(&Scrape) -> Result<Metrics, SourceError> + Send + Sync>;

/// A scrape of a path, as Prometheus asked for it.
pub struct Scrape {
    accept: String,
    query: String,
    authorization: String,
    deadline: Instant,
    /// Whether other agents may serve the path too.
    pub(crate) is_shared: bool,
    /// The only strong one, whose end is how the agent knows that the source returned: so a scrape can't be cloned
    over: Arc<AtomicBool>,
}

impl Scrape {
    /// The formats Prometheus takes, an HTTP `Accept` header's value, or `""` when it named none a source can use.
    /// Protobuf is left out where the proxy can't carry it.
    pub fn accept(&self) -> &str {
        &self.accept
    }

    /// Whether Prometheus would rather have protobuf than text, as when it scrapes native histograms: `MetricFamily`
    /// messages, each after its length, whose content type is
    /// `application/vnd.google.protobuf; proto=io.prometheus.client.MetricFamily; encoding=delimited`.
    pub fn wants_protobuf(&self) -> bool {
        preferred_format(&self.accept) == Format::Protobuf
    }

    /// The scrape's query string, percent-encoded, without its `?`.
    pub fn query(&self) -> &str {
        &self.query
    }

    /// The names of the only metrics to give, the values of the query's `name[]` parameters, or none for every metric.
    pub fn names(&self) -> Vec<String> {
        let parameters = form_urlencoded::parse(self.query.as_bytes());
        parameters.filter(|(name, _)| name == "name[]").map(|(_, value)| value.into_owned()).collect()
    }

    /// The scrape's `Authorization` header, if it has one.
    pub fn authorization(&self) -> Option<&str> {
        Some(self.authorization.as_str()).filter(|authorization| !authorization.is_empty())
    }

    /// How much longer the scrape may take, less each time it's asked. A scrape's time runs while it waits for others too,
    /// so a source can have less than the whole.
    pub fn timeout(&self) -> Duration {
        self.deadline.saturating_duration_since(Instant::now())
    }

    /// Whether the scrape has timed out, or the agent has stopped, so nobody waits for the metrics any more. A source that
    /// takes a while can look now and then, and return.
    pub fn is_over(&self) -> bool {
        self.over.load(SeqCst)
    }
}

/// Leaves out the value of the `Authorization` header.
impl fmt::Debug for Scrape {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Scrape")
            .field("accept", &self.accept)
            .field("query", &self.query)
            .field("timeout", &self.timeout())
            .field("is_shared", &self.is_shared)
            .field("is_over", &self.is_over())
            .finish_non_exhaustive()
    }
}

/// What a source gives a scrape: its metrics, in one of the formats Prometheus reads.
#[derive(Clone, Debug)]
pub struct Metrics {
    pub(crate) content_type: String,
    pub(crate) body: Vec<u8>,
}

impl Metrics {
    /// Metrics in Prometheus's text format.
    pub fn text(body: impl Into<String>) -> Self {
        Self::new(DEFAULT_CONTENT_TYPE, body.into())
    }

    /// Metrics in the format `content_type` names, such as `application/openmetrics-text; version=1.0.0; charset=utf-8`.
    pub fn new(content_type: impl Into<String>, body: impl Into<Vec<u8>>) -> Self {
        let content_type = Some(content_type.into()).filter(|content_type| !content_type.trim().is_empty());
        Self { content_type: content_type.unwrap_or_else(|| DEFAULT_CONTENT_TYPE.to_owned()), body: body.into() }
    }
}

/// Why a scrape got no metrics.
struct Failure {
    status: u16,
    /// What the proxy logs, and shows on its dashboard.
    reason: String,
    /// What the agent alone logs, or `""`: a source's words may not be the proxy's to know.
    cause: String,
}

impl Failure {
    fn new(status: u16, reason: impl Into<String>) -> Self {
        Self { status, reason: reason.into(), cause: String::new() }
    }

    fn unavailable(reason: &str, cause: String) -> Self {
        Self { status: 503, reason: reason.to_owned(), cause }
    }
}

impl Agent {
    /// Runs the scrape the proxy sent in `request`, which the agent got at `arrived`. Dropping it leaves the path's source
    /// behind.
    pub(crate) async fn scrape(&self, request: &ScrapeRequest, arrived: Instant) -> ScrapeResult {
        let scraped = match self.paths.iter().find(|path| path.name == request.path) {
            Some(path) => path.scrape(request, arrived, &self.settings).await,
            None => Err(Failure::new(404, "the agent has no such path")),
        };
        let result = scraped.unwrap_or_else(|Failure { status, reason, cause }| {
            warn!(path = ?shown(&request.path), status, reason, cause, "A scrape failed");
            ScrapeResult::failure(status, &reason)
        });
        if request.debug_enabled { result.with_url(IN_PROCESS) } else { result }
    }
}

/// A path the agent serves, as the proxy knows it.
pub(crate) struct ServedPath {
    pub(crate) name: String,
    /// The labels, as JSON.
    pub(crate) labels: String,
    pub(crate) source: Source,
    /// The calls to the source that outlasted their scrapes, each gone once it has returned. While one hasn't, the source
    /// isn't called, or each scrape would leave another behind.
    left_behind: Mutex<Vec<Weak<AtomicBool>>>,
}

impl ServedPath {
    pub(crate) fn new(name: String, labels: String, source: Source) -> Self {
        Self { name, labels, source, left_behind: Mutex::default() }
    }

    async fn scrape(
        &self,
        request: &ScrapeRequest,
        arrived: Instant,
        settings: &Settings,
    ) -> Result<ScrapeResult, Failure> {
        let longest = settings.scrape_timeout;
        let limit = duration_of(request.scrape_timeout_millis).map_or(longest, |asked| asked.min(longest));
        let too_long = || Failure::new(408, format!("the scrape took longer than {limit:?}"));
        let deadline = arrived + limit;
        if Instant::now() >= deadline {
            return Err(too_long());
        }
        if self.is_stuck() {
            return Err(Failure::new(503, "a call to the path's source that outlasted its scrape hasn't returned"));
        }

        let scrape = Scrape {
            accept: if request.protobuf { request.accept.clone() } else { text_only_accept(&request.accept) },
            query: request.encoded_query_params.clone(),
            authorization: request.auth_header.clone(),
            deadline,
            is_shared: settings.consolidated,
            over: Arc::default(),
        };
        let call = Call { path: self, over: Arc::downgrade(&scrape.over) };
        let source = self.source.clone();
        let runtime = Handle::current();
        let mut answered = on_own_thread("proxy-scrape", move || {
            let _entered = runtime.enter();
            let given = catch_unwind(AssertUnwindSafe(|| source(&scrape)));
            // Nothing takes the result by then, and compressing it takes time
            let is_late = scrape.is_over();
            // As the source returns, not once its result is ready, so the next scrape can call it
            drop(scrape);
            (!is_late).then(|| result_of(given))
        })
        .map_err(|error| Failure::unavailable("no thread to call the path's source on", error.to_string()))?;

        match timeout_at(deadline, &mut answered).await {
            Ok(Ok(Some(result))) => result,
            Ok(_) => Err(Failure::new(503, "the call to the path's source ended with no answer")),
            Err(_) => {
                call.end();
                // The next scrape waiting may be of this path, and a source that stops as its scrape does isn't stuck
                let _ = timeout(SOURCE_STOP_TIME, answered).await;
                Err(too_long())
            }
        }
    }

    fn is_stuck(&self) -> bool {
        let mut left_behind = self.left_behind.lock().unwrap_or_else(PoisonError::into_inner);
        left_behind.retain(|call| call.strong_count() > 0);
        !left_behind.is_empty()
    }
}

/// A call to a path's source, until its scrape ends, or is dropped.
struct Call<'a> {
    path: &'a ServedPath,
    /// What tells the source that its scrape is over, which is gone once the source has returned.
    over: Weak<AtomicBool>,
}

impl Call<'_> {
    /// Tells the source that its scrape is over, and returns whether it's still running.
    fn end(&self) -> bool {
        self.over.upgrade().inspect(|over| over.store(true, SeqCst)).is_some()
    }
}

impl Drop for Call<'_> {
    fn drop(&mut self) {
        if self.end() {
            let mut left_behind = self.path.left_behind.lock().unwrap_or_else(PoisonError::into_inner);
            left_behind.push(self.over.clone());
        }
    }
}

/// The result of what a source gave, or why it gave nothing: its error, or its panic.
fn result_of(given: Result<Result<Metrics, SourceError>, Box<dyn Any + Send>>) -> Result<ScrapeResult, Failure> {
    match given {
        Ok(Ok(metrics)) if metrics.body.len() > MAX_BODY_SIZE => {
            Err(Failure::new(413, format!("the body is over {MAX_BODY_SIZE} bytes")))
        }
        Ok(Ok(metrics)) => Ok(ScrapeResult::new(metrics)),
        Ok(Err(error)) => Err(Failure::unavailable("the path's source failed", describe(&*error))),
        Err(panic) => {
            let said =
                panic.downcast_ref::<&str>().copied().or_else(|| panic.downcast_ref::<String>().map(String::as_str));
            Err(Failure::unavailable("the path's source panicked", said.unwrap_or_default().to_owned()))
        }
    }
}

const PROTOBUF: &str = "application/vnd.google.protobuf";
const OPEN_METRICS: &str = "application/openmetrics-text";

/// The entries of `accept`, a scrape's `Accept` header, that a source answers in text, for a scrape whose body has to be:
/// those for the text formats, and for any type. Any client writes the header, so the ones to keep are named, not
/// protobuf's to drop; and one that names protobuf in a parameter goes too, since some libraries look for it anywhere in
/// the header.
pub(crate) fn text_only_accept(accept: &str) -> String {
    let is_text = |entry: &&str| {
        matches!(media_type(entry).as_str(), "text/plain" | OPEN_METRICS | "*/*")
            && !entry.to_ascii_lowercase().contains("protobuf")
    };
    accept.split(',').map(str::trim).filter(is_text).collect::<Vec<_>>().join(",")
}

/// The type and subtype of a content type, or of an entry of an `Accept` header, in lower case.
fn media_type(content_type: &str) -> String {
    content_type.split(';').next().unwrap_or_default().trim().to_ascii_lowercase()
}

/// Whether `content_type` is protobuf's, whose bytes no text can hold.
pub(crate) fn is_protobuf(content_type: &str) -> bool {
    media_type(content_type) == PROTOBUF
}

/// The formats Prometheus reads.
#[derive(Clone, Copy, Debug, PartialEq)]
pub(crate) enum Format {
    Protobuf,
    OpenMetrics,
    Text,
}

/// The format that `accept`, a scrape's `Accept` header, prefers, the first of those it likes the same. Text's when it
/// names none of them.
pub(crate) fn preferred_format(accept: &str) -> Format {
    let mut best = (0.0, Format::Text);
    for entry in accept.to_ascii_lowercase().split(',') {
        let parameter = |wanted: &str| {
            let mut parameters = entry.split(';').skip(1).filter_map(|parameter| parameter.split_once('='));
            parameters.find(|(name, _)| name.trim() == wanted).map(|(_, value)| value.trim())
        };
        let format = match media_type(entry).as_str() {
            PROTOBUF
                if parameter("proto") == Some("io.prometheus.client.metricfamily")
                    && parameter("encoding") == Some("delimited") =>
            {
                Format::Protobuf
            }
            OPEN_METRICS => Format::OpenMetrics,
            "text/plain" => Format::Text,
            _ => continue,
        };
        let quality = parameter("q").map_or(1.0, |quality| quality.parse().unwrap_or(0.0));
        if quality > best.0 {
            best = (quality, format);
        }
    }
    best.1
}
