//! The agent's settings, and the checks that find a mistake as the program starts.

use std::{
    collections::{BTreeMap, HashSet},
    env, fmt,
    sync::Arc,
    time::Duration,
};

use base64::prelude::*;
use tonic::{
    metadata::{Ascii, MetadataValue},
    transport::Endpoint,
};
use tracing::warn;

use crate::{
    Agent, Metrics, Scrape, SourceError, Tls,
    dial::{Address, Network},
    scrape::{ServedPath, Source},
    tls,
};

/// The port of a proxy given without one.
const DEFAULT_PORT: u16 = 50051;
/// The longest a scrape may take, which is the JVM agent's default.
const DEFAULT_SCRAPE_TIMEOUT: Duration = Duration::from_secs(15);
/// The longest the agent waits for anything, which is any time at all to a scrape, and one its clock can hold.
const LONGEST_WAIT: Duration = Duration::from_secs(24 * 60 * 60);
/// The JVM agent runs one at once, but here a slow path would hold up every other.
const DEFAULT_MAX_CONCURRENT_SCRAPES: usize = 4;
/// The name a proxy's certificate is checked for when `PROMETHEUS_PROXY_AUTHORITY` doesn't give one, as the JVM agent's
/// `fromEnvironment()` has it.
const DEFAULT_SERVER_NAME: &str = "prometheus-proxy";

/// An agent's settings, from [`Agent::builder`] or [`Agent::from_env`]. A proxy and a path are required.
#[derive(Debug)]
pub struct Builder {
    name: Option<String>,
    pub(crate) proxies: Vec<String>,
    paths: Vec<Path>,
    pub(crate) token: Option<Token>,
    pub(crate) tls: Option<Tls>,
    consolidated: bool,
    scrape_timeout: Duration,
    max_concurrent_scrapes: usize,
}

/// An agent's token, which its settings' `Debug` text doesn't give away.
pub(crate) struct Token(String);

impl Token {
    /// The value of the header that carries it, or none for an empty one.
    fn header(&self, problems: &mut Vec<String>) -> Option<MetadataValue<Ascii>> {
        if self.0.is_empty() {
            return None;
        }
        // A header can carry more, as bytes, which a proxy wouldn't read as the token it was given
        let is_plain = self.0.bytes().all(|byte| matches!(byte, b' '..=b'~'));
        let Some(mut value) = self.0.parse::<MetadataValue<Ascii>>().ok().filter(|_| is_plain) else {
            problems.push("the token has a character a header can't".to_owned());
            return None;
        };
        value.set_sensitive(true);
        Some(value)
    }

    #[cfg(test)]
    pub(crate) fn text(&self) -> &str {
        &self.0
    }
}

impl fmt::Debug for Token {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("set")
    }
}

impl Builder {
    pub(crate) fn new() -> Self {
        Self {
            name: None,
            proxies: Vec::new(),
            paths: Vec::new(),
            token: None,
            tls: None,
            consolidated: false,
            scrape_timeout: DEFAULT_SCRAPE_TIMEOUT,
            max_concurrent_scrapes: DEFAULT_MAX_CONCURRENT_SCRAPES,
        }
    }

    pub(crate) fn from_vars(vars: impl Fn(&str) -> Option<String>) -> Result<Self, Error> {
        let var = |name| vars(name).filter(|value| !value.trim().is_empty());
        let mut builder = Self::new();
        let proxies = var("PROMETHEUS_PROXY").unwrap_or_default();
        builder.proxies =
            proxies.split(',').map(str::trim).filter(|proxy| !proxy.is_empty()).map(str::to_owned).collect();
        builder.token = var("PROMETHEUS_AGENT_TOKEN").map(|token| Token(token.trim().to_owned()));
        if let Some(certificate) = var("PROMETHEUS_PROXY_CERT") {
            let certificate = pem_of(certificate).ok_or_else(|| {
                Error(vec!["PROMETHEUS_PROXY_CERT holds no certificate, as PEM or its base64".to_owned()])
            })?;
            let name = var("PROMETHEUS_PROXY_AUTHORITY");
            let name = name.as_deref().map_or(DEFAULT_SERVER_NAME, str::trim);
            builder.tls = Some(Tls::new().ca_certificate(certificate).server_name(name));
        }
        Ok(builder)
    }

    /// What the proxy's dashboard and service discovery call the agent, `Unnamed-` and the machine's host name by default.
    pub fn name(mut self, name: impl Into<String>) -> Self {
        self.name = Some(name.into());
        self
    }

    /// Adds a proxy to connect to, a `host:port`, or a host alone for port 50051. Give several in order of preference: the
    /// agent moves to the next when it can't register with one, and starts from the first again when a connection drops.
    pub fn proxy(mut self, proxy: impl Into<String>) -> Self {
        self.proxies.push(proxy.into());
        self
    }

    /// Whether the settings name a proxy, for a program that is meant to run without one too.
    pub fn names_proxy(&self) -> bool {
        self.proxies.iter().any(|proxy| !proxy.trim().is_empty())
    }

    /// Adds a path the agent serves through the proxy.
    pub fn path(mut self, path: Path) -> Self {
        self.paths.push(path);
        self
    }

    /// The agent's token, for a proxy that asks for one. Without [TLS](Self::tls), it crosses the network as it is.
    pub fn token(mut self, token: impl Into<String>) -> Self {
        self.token = Some(Token(token.into()));
        self
    }

    /// Connects with TLS, set up as `tls` alone says. Without it, the agent connects in plaintext, even to a proxy given
    /// with `https://`.
    pub fn tls(mut self, tls: Tls) -> Self {
        self.tls = Some(tls);
        self
    }

    /// Adds a [client certificate](Tls::client_certificate) to the TLS set so far, as [`Agent::from_env`] sets it, or
    /// connects with TLS that has only that.
    ///
    /// ```no_run
    /// use std::fs;
    ///
    /// use prometheus_proxy_agent::Agent;
    ///
    /// # fn main() -> Result<(), Box<dyn std::error::Error>> {
    /// let settings = Agent::from_env()?.client_certificate(fs::read("agent.pem")?, fs::read("agent.key")?);
    /// # Ok(())
    /// # }
    /// ```
    pub fn client_certificate(mut self, certificate: impl Into<Vec<u8>>, key: impl Into<Vec<u8>>) -> Self {
        self.tls = Some(self.tls.unwrap_or_default().client_certificate(certificate, key));
        self
    }

    /// Lets other agents that set it too serve the same paths, whose metrics the proxy joins.
    pub fn consolidated(mut self, consolidated: bool) -> Self {
        self.consolidated = consolidated;
        self
    }

    /// The longest a scrape may take, 15 seconds by default. A scrape stops sooner when Prometheus's own timeout is
    /// shorter.
    pub fn scrape_timeout(mut self, timeout: Duration) -> Self {
        self.scrape_timeout = timeout;
        self
    }

    /// How many scrapes run at once, 4 by default.
    pub fn max_concurrent_scrapes(mut self, scrapes: usize) -> Self {
        self.max_concurrent_scrapes = scrapes;
        self
    }

    /// The agent, or an error that names every setting that can't work. It connects to nothing: [`Agent::run`] does.
    pub fn build(self) -> Result<Agent, Error> {
        let mut problems = Vec::new();
        let host_name = gethostname::gethostname().to_string_lossy().into_owned();
        let proxies = self.checked_proxies(&mut problems);
        let paths = served_paths(self.paths, &mut problems);
        let token = self.token.as_ref().and_then(|token| token.header(&mut problems));
        if self.scrape_timeout.is_zero() {
            problems.push("scrape_timeout is zero".to_owned());
        }
        if self.max_concurrent_scrapes == 0 {
            problems.push("max_concurrent_scrapes is zero".to_owned());
        }
        let launch_id = launch_id().unwrap_or_else(|error| {
            problems.push(format!("no random numbers for the agent's launch ID: {error}"));
            String::new()
        });
        if !problems.is_empty() {
            return Err(Error(problems));
        }
        if self.tls.is_none() {
            warn_of_plaintext(token.is_some(), &self.proxies, &proxies);
        }
        let settings = Settings {
            name: self.name.filter(|name| !name.is_empty()).unwrap_or_else(|| format!("Unnamed-{host_name}")),
            host_name,
            launch_id,
            token,
            consolidated: self.consolidated,
            scrape_timeout: self.scrape_timeout.min(LONGEST_WAIT),
            max_concurrent_scrapes: self.max_concurrent_scrapes,
        };
        let addresses: Vec<_> = proxies.iter().map(|proxy| proxy.address.clone()).collect();
        Ok(Agent::new(settings, proxies, paths, Arc::new(Network::from_vars(env_var, &addresses))))
    }

    fn checked_proxies(&self, problems: &mut Vec<String>) -> Vec<Proxy> {
        if self.proxies.is_empty() {
            problems.push("no proxy to connect to".to_owned());
        }
        let tls_problems = self.tls.as_ref().map(Tls::problems).unwrap_or_default();
        let tls = self.tls.as_ref().filter(|_| tls_problems.is_empty());
        problems.extend(tls_problems);
        let mut proxies = Vec::new();
        for spec in &self.proxies {
            let proxy = parse_endpoint(spec).and_then(|address| {
                let client = tls.map(|tls| tls.client(&address)).transpose()?;
                Ok(Proxy { endpoint: tls::endpoint(&address, tls), tls: client, address })
            });
            match proxy {
                Ok(proxy) => proxies.push(proxy),
                // TLS that can't be set up can't be for any
                Err(problem) if problems.contains(&problem) => {}
                Err(problem) => problems.push(problem),
            }
        }
        proxies
    }
}

/// The settings that can't work, as [`Builder::build`] found them.
#[derive(Debug)]
pub struct Error(Vec<String>);

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "the agent can't be set up: {}", self.0.join("; "))
    }
}

impl std::error::Error for Error {}

/// A path the agent serves through the proxy, and what answers its scrapes.
pub struct Path {
    name: String,
    source: Source,
    labels: BTreeMap<String, String>,
}

impl Path {
    /// A path Prometheus scrapes on the proxy, one segment, such as `orders_metrics`, answered by `source`, called in this
    /// process for each scrape.
    ///
    /// Each call is on a thread of its own, so it may block, on the program's async code too: the thread has the context of
    /// the runtime the agent runs on, for `Handle::current().block_on(…)`. One that fails or panics fails its scrape, not
    /// the program, unless the program is built with `panic = "abort"`. One still running when its scrape times out is left
    /// behind, and the path isn't called again until it returns: [`Scrape::is_over`] tells it to stop.
    pub fn new(
        path: impl Into<String>,
        source: impl Fn(&Scrape) -> Result<Metrics, SourceError> + Send + Sync + 'static,
    ) -> Self {
        Self { name: path.into(), source: Arc::new(source), labels: BTreeMap::new() }
    }

    /// Adds a label to the path's target in the proxy's service discovery.
    pub fn label(mut self, name: impl Into<String>, value: impl Into<String>) -> Self {
        self.labels.insert(name.into(), value.into());
        self
    }
}

impl fmt::Debug for Path {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Path").field("path", &self.name).field("labels", &self.labels).finish_non_exhaustive()
    }
}

/// The settings a connection goes by, checked, and with their defaults.
pub(crate) struct Settings {
    pub(crate) name: String,
    pub(crate) host_name: String,
    /// What tells the proxy that a new connection is the same agent's.
    pub(crate) launch_id: String,
    pub(crate) token: Option<MetadataValue<Ascii>>,
    pub(crate) consolidated: bool,
    pub(crate) scrape_timeout: Duration,
    pub(crate) max_concurrent_scrapes: usize,
}

/// A proxy to connect to.
pub(crate) struct Proxy {
    pub(crate) address: Address,
    pub(crate) endpoint: Endpoint,
    pub(crate) tls: Option<tls::Client>,
}

/// An environment variable's value.
pub(crate) fn env_var(name: &str) -> Option<String> {
    Some(env::var_os(name)?.to_string_lossy().into_owned())
}

fn launch_id() -> Result<String, getrandom::Error> {
    let mut id = [0; 16];
    getrandom::fill(&mut id)?;
    Ok(format!("{:032x}", u128::from_ne_bytes(id)))
}

/// The PEM in `certificate`, which is PEM or its base64, whose lines may be wrapped; `None` when it holds no certificate.
/// PEM on one line has `\n` for its line breaks, and either can have quotes around it that an env file left. As the JVM
/// agent reads it (docs/security/tls.md on the docs site).
fn pem_of(certificate: String) -> Option<Vec<u8>> {
    let certificate = certificate.trim_matches(|c: char| c.is_whitespace() || matches!(c, '"' | '\'')).to_owned();
    let unwrapped: String = certificate.split_whitespace().collect();
    let decoded = BASE64_STANDARD.decode(unwrapped).ok().and_then(|text| String::from_utf8(text).ok());
    [Some(certificate), decoded].into_iter().flatten().find_map(|text| {
        let pem = text[text.find("-----BEGIN")?..].trim();
        let pem = if pem.contains('\n') { pem.to_owned() } else { pem.replace(r"\n", "\n") };
        tls::holds_certificates(pem.as_bytes()).then(|| pem.into_bytes())
    })
}

/// Warns of an agent without TLS that sends a token, or whose settings read as if it had TLS: `specs` gives `proxies`.
fn warn_of_plaintext(has_token: bool, specs: &[String], proxies: &[Proxy]) {
    if has_token {
        warn!("The agent has a token but not TLS, so anyone who can see its traffic can read the token");
    }
    for (spec, proxy) in specs.iter().zip(proxies) {
        if spec.trim().to_ascii_lowercase().starts_with("https://") {
            let proxy = proxy.address.to_string();
            warn!(
                proxy,
                "The proxy is given with https://, but the agent has no TLS settings, so it connects in plaintext"
            );
        }
    }
}

/// The address of the proxy `spec` gives, with or without a port, and with or without a scheme, which is dropped.
fn parse_endpoint(spec: &str) -> Result<Address, String> {
    let address = spec.trim();
    let address = match address.split_once("://") {
        Some((scheme, rest)) if ["http", "https"].iter().any(|known| scheme.eq_ignore_ascii_case(known)) => rest,
        _ => address,
    };
    Address::parse(address, DEFAULT_PORT).map_err(|problem| format!("proxy {spec:?} {problem}"))
}

fn served_paths(paths: Vec<Path>, problems: &mut Vec<String>) -> Vec<ServedPath> {
    if paths.is_empty() {
        problems.push("no path to serve".to_owned());
    }
    let mut names = HashSet::new();
    let mut served = Vec::new();
    for Path { name: given, source, labels } in paths {
        let name = given.strip_prefix('/').unwrap_or(&given).to_owned();
        if let Some(problem) = path_problem(&name) {
            problems.push(format!("the path {given:?} {problem}"));
        }
        if !names.insert(name.clone()) {
            problems.push(format!("the path {name:?} is given twice"));
        }
        for label in labels.keys().filter(|label| !is_label_name(label)) {
            problems.push(format!("the path {given:?}: the label name {label:?} isn't one Prometheus takes"));
        }
        served.push(ServedPath::new(name, labels_json(&labels), source));
    }
    served
}

/// Whether every Prometheus version takes `name` in service discovery: one it refuses would fail the proxy's whole
/// response.
fn is_label_name(name: &str) -> bool {
    !name.starts_with(|c: char| c.is_ascii_digit())
        && !name.is_empty()
        && name.chars().all(|c| c == '_' || c.is_ascii_alphanumeric())
}

/// `labels` as the proxy takes them, a JSON object of strings.
pub(crate) fn labels_json(labels: &BTreeMap<String, String>) -> String {
    let pairs: Vec<_> = labels.iter().map(|(name, value)| format!("{}:{}", quoted(name), quoted(value))).collect();
    format!("{{{}}}", pairs.join(","))
}

fn quoted(text: &str) -> String {
    let mut json = String::from('"');
    for c in text.chars() {
        match c {
            '"' | '\\' => json.extend(['\\', c]),
            '\0'..='\x1f' => json.push_str(&format!("\\u{:04x}", u32::from(c))),
            _ => json.push(c),
        }
    }
    json.push('"');
    json
}

/// Why the proxy would refuse `path`, a path without its leading slash, so a mistake shows as the program starts. The
/// rules are the JVM agent's (`AgentValues.pathProblem`).
pub(crate) fn path_problem(path: &str) -> Option<&'static str> {
    // As a server that decodes them reads them
    let decoded = path.replace("%2e", ".").replace("%2E", ".");
    let lower = path.to_ascii_lowercase();
    if path.is_empty() {
        Some("is blank")
    } else if path.contains(is_unusable_in_path) {
        Some("has a space, or a control, formatting, '?' or '#' character, which a scrape's request can't")
    } else if ["/", "\\", "%2f", "%5c"].iter().any(|slash| lower.contains(slash)) {
        Some("isn't one segment, with no slash after the first")
    } else if matches!(decoded.split(';').next(), Some("." | "..")) {
        Some("is one a server resolves to another path")
    } else {
        None
    }
}

fn is_unusable_in_path(c: char) -> bool {
    matches!(c, '?' | '#') || c.is_control() || c.is_whitespace() || is_formatting(c)
}

/// Whether `c` is one of Unicode's formatting characters (its category Cf, as of Unicode 17), which show as nothing.
pub(crate) fn is_formatting(c: char) -> bool {
    matches!(
        c,
        '\u{00ad}' | '\u{0600}'..='\u{0605}' | '\u{061c}' | '\u{06dd}' | '\u{070f}' | '\u{0890}'..='\u{0891}' | '\u{08e2}' | '\u{180e}' | '\u{200b}'..='\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2060}'..='\u{2064}' | '\u{2066}'..='\u{206f}' | '\u{feff}' | '\u{fff9}'..='\u{fffb}' | '\u{110bd}' | '\u{110cd}' | '\u{13430}'..='\u{1343f}' | '\u{1bca0}'..='\u{1bca3}' | '\u{1d173}'..='\u{1d17a}' | '\u{e0001}' | '\u{e0020}'..='\u{e007f}'
    )
}
