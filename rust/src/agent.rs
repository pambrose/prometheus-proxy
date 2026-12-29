//! The agent: what it's made of, and how it stays connected.

use std::{
    collections::HashMap,
    convert::Infallible,
    fmt,
    sync::{
        Arc,
        atomic::{AtomicBool, AtomicUsize, Ordering::SeqCst},
    },
    time::Duration,
};

use tokio::time::{Instant, sleep_until};
use tracing::{debug, info, warn};

use crate::{
    Builder, Error,
    config::{Proxy, Settings, env_var},
    connection::{Connection, Reason},
    dial::Dial,
    log::{shown, warn_if},
    scrape::ServedPath,
};

/// The least time from one attempt to connect to the next.
const RECONNECT_PAUSE: Duration = Duration::from_secs(3);
/// How long a failure that repeats is logged only at DEBUG after a warning of it.
const WARNING_INTERVAL: Duration = Duration::from_secs(10 * 60);
/// How many reasons for the same thing failing are worth a warning in that time, since each one's text could be new.
const MAX_REASONS: usize = 5;

/// Connects to a proxy, and answers the scrapes the proxy sends it with its paths' sources.
pub struct Agent {
    pub(crate) settings: Settings,
    pub(crate) proxies: Vec<Proxy>,
    pub(crate) paths: Vec<ServedPath>,
    pub(crate) dial: Arc<dyn Dial>,
    pub(crate) status: Status,
}

impl Agent {
    /// The settings of an agent, to add its proxy and its paths to.
    pub fn builder() -> Builder {
        Builder::new()
    }

    /// The settings of an agent with the proxy, and how to reach it, from the environment, to add its paths to:
    ///
    /// - `PROMETHEUS_PROXY` adds [proxies](Builder::proxy), separated by commas.
    /// - `PROMETHEUS_AGENT_TOKEN` sets the [token](Builder::token).
    /// - `PROMETHEUS_PROXY_CERT`, a certificate to trust, as PEM or its base64, sets [TLS](Builder::tls), with
    ///   `PROMETHEUS_PROXY_AUTHORITY` as its [server name](crate::Tls::server_name), or `prometheus-proxy` without one.
    ///   For a proxy that asks for the agent's certificate too, add a [client certificate](Builder::client_certificate).
    ///
    /// These are the variables, with the meanings, that the JVM agent's `fromEnvironment()` reads. One that isn't set, or
    /// is blank, sets nothing, so a program that is meant to run without a proxy too can ask
    /// [`names_proxy`](Builder::names_proxy).
    ///
    /// The error is for a certificate that isn't one.
    pub fn from_env() -> Result<Builder, Error> {
        Builder::from_vars(env_var)
    }

    pub(crate) fn new(settings: Settings, proxies: Vec<Proxy>, paths: Vec<ServedPath>, dial: Arc<dyn Dial>) -> Self {
        let addresses = proxies.iter().map(|proxy| proxy.address.to_string()).collect();
        let status = Status(Arc::new(Shared {
            proxies: addresses,
            current: AtomicUsize::new(0),
            is_connected: AtomicBool::new(false),
        }));
        Self { settings, proxies, paths, dial, status }
    }

    /// Whether the agent is connected, and to what, which can be asked while it runs.
    pub fn status(&self) -> Status {
        self.status.clone()
    }

    /// Connects the agent to a proxy, and answers the proxy's scrapes until `shutdown` completes, then disconnects. It
    /// never gives up: when it can't connect, or a connection drops, it tries again every 3 seconds, and logs why.
    ///
    /// Dropping the future stops the agent too. Either way, a source that hasn't returned is left behind.
    ///
    /// ```no_run
    /// # async fn run(agent: prometheus_proxy_agent::Agent) {
    /// // Until the program ends
    /// tokio::spawn(agent.run(std::future::pending::<()>()));
    /// # }
    /// ```
    pub async fn run(self, shutdown: impl Future) {
        tokio::select! {
            biased;
            _ = shutdown => {}
            never = self.stay_connected() => match never {},
        }
        info!("The agent stopped");
    }

    async fn stay_connected(&self) -> Infallible {
        let mut known = Known::of(self.proxies.len(), self.paths.len());
        let mut current = 0;
        loop {
            let next_attempt = Instant::now() + RECONNECT_PAUSE;
            let (was_registered, ended) = match Connection::open(self, current, &mut known).await {
                Ok((connection, standings)) => (true, connection.serve(standings, &mut known).await),
                Err(ended) => (false, ended),
            };
            self.dial.note(&self.proxies[current].address, was_registered);
            let proxy = self.status.proxy_endpoint();
            let is_news = known.warnings.is_news(current, ended.step, &ended.reason.kind());
            let error = shown(&ended.reason.to_string());
            warn_if!(is_news, error = ?error, during = ended.step, proxy, "The agent isn't connected to its proxy, and tries again");
            // The list is an order of preference, so a connection that worked and dropped starts it again
            let has_dropped = was_registered && !matches!(ended.reason, Reason::NothingToServe);
            current = if has_dropped { 0 } else { (current + 1) % self.proxies.len() };
            self.status.0.current.store(current, SeqCst);
            sleep_until(next_attempt).await;
        }
    }

    #[cfg(test)]
    pub(crate) fn dialing(self, dial: impl Dial + 'static) -> Self {
        Self { dial: Arc::new(dial), ..self }
    }
}

impl fmt::Debug for Agent {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Agent").field("name", &self.settings.name).field("status", &self.status).finish_non_exhaustive()
    }
}

/// Whether an agent is connected, and to what, as for a health check.
#[derive(Clone)]
pub struct Status(Arc<Shared>);

struct Shared {
    proxies: Vec<String>,
    /// The index of the proxy the agent is connected to, or tries next.
    current: AtomicUsize,
    is_connected: AtomicBool,
}

impl Status {
    /// Whether the agent is registered with a proxy. A program can do its work without its metrics, so think twice before
    /// failing its liveness check on it.
    pub fn is_connected(&self) -> bool {
        self.0.is_connected.load(SeqCst)
    }

    /// The proxy the agent is connected to or, when it isn't, the one it's trying.
    pub fn proxy_endpoint(&self) -> &str {
        &self.0.proxies[self.0.current.load(SeqCst)]
    }

    /// Has the agent count as connected until what's returned is dropped.
    pub(crate) fn connected(&self) -> impl Drop + use<> {
        struct Connected(Status);
        impl Drop for Connected {
            fn drop(&mut self) {
                self.0.0.is_connected.store(false, SeqCst);
            }
        }
        self.0.is_connected.store(true, SeqCst);
        Connected(self.clone())
    }
}

impl fmt::Debug for Status {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Status")
            .field("is_connected", &self.is_connected())
            .field("proxy_endpoint", &self.proxy_endpoint())
            .finish()
    }
}

/// What the agent knows from its earlier connections.
pub(crate) struct Known {
    /// Whether each proxy, by its index, said its transport filter is off.
    pub(crate) filter_off: Vec<bool>,
    /// Who has each of the agent's paths, by their indexes.
    pub(crate) losses: Vec<Loss>,
    pub(crate) warnings: Warnings,
}

/// Whether the proxy gave a path to another agent, or refused it to this one and then said it's free. It outlasts the
/// connection, so the next one doesn't take the path from an agent that serves it.
#[derive(Clone, Default)]
pub(crate) struct Loss {
    pub(crate) is_lost: bool,
    /// The agent that has the path, `""` for none, or one not known.
    pub(crate) holder: String,
}

impl Known {
    pub(crate) fn of(proxies: usize, paths: usize) -> Self {
        Self { filter_off: vec![false; proxies], losses: vec![Loss::default(); paths], warnings: Warnings::default() }
    }
}

/// When the agent last warned of each failure: by its proxy's index and the call or the path that failed, then by why.
#[derive(Default)]
pub(crate) struct Warnings(HashMap<(usize, String), HashMap<String, Instant>>);

impl Warnings {
    /// Whether a failure is worth a warning. An agent that can't connect tries every 3 seconds and can fail the same way
    /// each time, so what it warned of less than 10 minutes ago isn't.
    pub(crate) fn is_news(&mut self, proxy: usize, of: &str, kind: &str) -> bool {
        let warned = self.0.entry((proxy, of.to_owned())).or_default();
        warned.retain(|_, at| at.elapsed() < WARNING_INTERVAL);
        let is_news = warned.len() < MAX_REASONS && !warned.contains_key(kind);
        if is_news {
            warned.insert(kind.to_owned(), Instant::now());
        }
        is_news
    }
}
