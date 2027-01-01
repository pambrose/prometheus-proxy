//! How the agent reaches a proxy: at its address, or through the network's HTTP proxy.

use std::{
    fmt, io,
    net::{IpAddr, Ipv6Addr, SocketAddr, ToSocketAddrs},
    str::FromStr,
    sync::{
        Arc, Mutex, MutexGuard, PoisonError,
        atomic::{AtomicBool, Ordering::SeqCst},
    },
    thread,
    time::Duration,
};

use base64::prelude::*;
use futures_util::future::{BoxFuture, ready};
use hyper_util::{
    client::legacy::connect::{HttpConnector, dns::Name},
    rt::TokioIo,
};
use percent_encoding::percent_decode_str;
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    net::TcpStream,
    sync::{Notify, oneshot},
    time::{Instant, timeout},
};
use tonic::transport::Uri;
pub(crate) use tower::BoxError;
use tower::{Service, service_fn};
use tracing::warn;

/// Why a channel isn't given another connection.
#[derive(Debug)]
pub(crate) struct TakesNoCalls;

impl fmt::Display for TakesNoCalls {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("the connection takes no more calls")
    }
}

impl std::error::Error for TakesNoCalls {}

/// Where something listens: a proxy, or the network's HTTP proxy.
#[derive(Clone, Debug, PartialEq)]
pub(crate) struct Address {
    /// A name or an IP address, an IPv6 one without its brackets.
    pub(crate) host: String,
    pub(crate) port: u16,
}

impl Address {
    /// The address `text` gives, with `default_port` when it has none, or why the agent can't dial it. That never quotes
    /// `text`, which can hold a password.
    pub(crate) fn parse(text: &str, default_port: u16) -> Result<Self, &'static str> {
        const NOT_ONE: &str = "isn't a host and port";
        let (host, port) = split_address(text).ok_or(NOT_ONE)?;
        if host.is_empty() {
            return Err("has no host");
        }
        let port = port.map_or(Some(default_port), port_number).ok_or("has a port that isn't from 1 to 65535")?;
        let address = Self { host: host.to_owned(), port };
        // Anything with a colon has to be an IPv6 address, and a URL's other parts would end the host early
        let is_host = !host.contains('@') && (!host.contains(':') || Ipv6Addr::from_str(host).is_ok());
        let shown = address.to_string();
        let url = format!("http://{shown}").parse::<Uri>().ok().filter(|_| is_host);
        let is_whole = url.is_some_and(|url| url.authority().is_some_and(|authority| *authority == *shown));
        if is_whole { Ok(address) } else { Err(NOT_ONE) }
    }

    pub(crate) fn uri(&self, scheme: &str) -> Uri {
        format!("{scheme}://{self}").parse().expect("an address is one a URL holds")
    }
}

impl fmt::Display for Address {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}:{}", in_url(&self.host), self.port)
    }
}

/// `host` as a URL has it, with brackets around an IPv6 address.
pub(crate) fn in_url(host: &str) -> String {
    if host.contains(':') { format!("[{host}]") } else { host.to_owned() }
}

/// The host and the port, if there is one, of `address`: `host`, `host:port`, an IPv6 address, or `[an IPv6 address]`
/// with or without `:port`. `None` for brackets that don't match, or have something else after them.
fn split_address(address: &str) -> Option<(&str, Option<&str>)> {
    if let Some(bracketed) = address.strip_prefix('[') {
        let (host, rest) = bracketed.split_once(']')?;
        return if rest.is_empty() { Some((host, None)) } else { Some((host, Some(rest.strip_prefix(':')?))) };
    }
    match address.split_once(':') {
        Some((host, port)) if !port.contains(':') => Some((host, Some(port))),
        _ => Some((address, None)),
    }
}

/// `port` as a number from 1 to 65535, which `u16`'s parser alone would take with a sign.
fn port_number(port: &str) -> Option<u16> {
    let digits = port.bytes().all(|byte| byte.is_ascii_digit());
    port.parse().ok().filter(|number| digits && *number > 0)
}

/// A connection's bytes, both ways: TCP's, but for the tests'.
pub(crate) trait Io: AsyncRead + AsyncWrite + Send + Unpin {}

impl<T: AsyncRead + AsyncWrite + Send + Unpin> Io for T {}

pub(crate) type Dialing = BoxFuture<'static, Result<Box<dyn Io>, BoxError>>;

/// What the agent connects with.
pub(crate) trait Dial: Send + Sync {
    /// Connects to `to`, at one of the addresses that are `untried`, and takes it off them.
    fn dial(&self, to: &Address, untried: &Untried) -> Dialing;
}

/// The most an attempt may take to get the agent's ID from a proxy, which the addresses of its name share.
pub(crate) const REACH_LIMIT: Duration = Duration::from_secs(30);
/// The least an address has for each of its answers, however many the name has, and so the one thing that takes an
/// attempt past [`REACH_LIMIT`]. Enough for a link whose round trips take a second.
const MIN_SHARE: Duration = Duration::from_secs(5);
/// The most the network's HTTP proxy may take to open a tunnel. Less than [`REACH_LIMIT`], whose end wouldn't name it.
const TUNNEL_LIMIT: Duration = Duration::from_secs(25);

/// The addresses of a name that an attempt has yet to connect to, once it has connected to one. TCP goes on by itself from
/// an address it can't connect to, but one may take the connection and then be no proxy, as a load balancer with nothing
/// behind it does, or have the wrong certificate.
#[derive(Clone)]
pub(crate) struct Untried {
    addresses: Arc<Mutex<Option<Vec<SocketAddr>>>>,
    /// When the attempt's time is up.
    until: Instant,
}

impl Default for Untried {
    /// Those of an attempt that starts now.
    fn default() -> Self {
        Self { addresses: Arc::default(), until: Instant::now() + REACH_LIMIT }
    }
}

impl Untried {
    pub(crate) fn has_any(&self) -> bool {
        self.lock().as_ref().is_some_and(|addresses| !addresses.is_empty())
    }

    /// How long the address connected to may take to answer: its share of the time left, the rest being the untried
    /// ones'.
    pub(crate) fn share(&self) -> Duration {
        self.share_of(1 + self.lock().as_ref().map_or(0, Vec::len))
    }

    /// What each of this many addresses has of the time left, in whole seconds, since the agent logs it.
    fn share_of(&self, addresses: usize) -> Duration {
        let left = self.until.saturating_duration_since(Instant::now());
        Duration::from_secs((left.as_secs_f64() / addresses as f64).round() as u64).max(MIN_SHARE)
    }

    pub(crate) fn take(&self) -> Option<Vec<SocketAddr>> {
        self.lock().take()
    }

    /// Keeps what's left of `addresses` once TCP has connected to `connected`. It tries IPv4 addresses and IPv6 ones side
    /// by side, so it has given up on those of that one's kind ahead of it. That one may not be there: 0.0.0.0 is connected
    /// to as 127.0.0.1.
    pub(crate) fn keep_rest(&self, mut addresses: Vec<SocketAddr>, connected: IpAddr) {
        let mut is_ahead = true;
        addresses.retain(|address| {
            is_ahead &= address.ip() != connected;
            address.ip() != connected && !(is_ahead && address.is_ipv4() == connected.is_ipv4())
        });
        *self.lock() = Some(addresses);
    }

    fn lock(&self) -> MutexGuard<'_, Option<Vec<SocketAddr>>> {
        self.addresses.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

/// Whether a channel may dial again, which it may not until it's told to.
#[derive(Default)]
pub(crate) struct Redials {
    are_allowed: AtomicBool,
    refused: Notify,
}

impl Redials {
    pub(crate) fn allow(&self) {
        self.are_allowed.store(true, SeqCst);
    }

    /// Waits until the channel has been refused another connection, so none of its calls can go out.
    pub(crate) async fn refused(&self) {
        self.refused.notified().await;
    }
}

/// Makes a gRPC channel's connections, after the `first`, which is made. A channel dials again by itself, at its next
/// call, once its connection drops or takes no more calls. A proxy, or nginx before it, can say it takes no more, with
/// the open streams going on, when a connection is old.
pub(crate) fn dialer(
    dial: Arc<dyn Dial>,
    to: Address,
    first: Box<dyn Io>,
    redials: Arc<Redials>,
) -> impl Service<Uri, Response = TokioIo<Box<dyn Io>>, Error = BoxError, Future: Send> + Send {
    let mut first = Some(first);
    service_fn(move |_| {
        let dialing = match first.take() {
            Some(first) => Ok(Box::pin(ready(Ok(first))) as Dialing),
            // The proxy has answered, so any of its addresses will do
            None if redials.are_allowed.load(SeqCst) => Ok(dial.dial(&to, &Untried::default())),
            None => {
                redials.refused.notify_one();
                Err(TakesNoCalls)
            }
        };
        async move { Ok(TokioIo::new(dialing?.await?)) }
    })
}

/// How names are looked up and connections made.
#[derive(Clone)]
pub(crate) struct Tcp {
    pub(crate) lookup: Arc<Lookup>,
    /// The most a connection may take, which a name's addresses share, so that one that doesn't answer leaves time for the
    /// next. Less than the agent gives an attempt.
    pub(crate) limit: Duration,
}

/// Looks up a name's addresses, whose ports are ignored.
type Lookup = dyn Fn(&str) -> io::Result<Vec<SocketAddr>> + Send + Sync;

impl Default for Tcp {
    fn default() -> Self {
        Self { lookup: Arc::new(|name| Ok((name, 0).to_socket_addrs()?.collect())), limit: Duration::from_secs(20) }
    }
}

/// The network the program is on.
pub(crate) struct Network {
    tcp: Tcp,
    http_proxy: Option<HttpProxy>,
    no_proxy: NoProxy,
}

impl Network {
    /// The network, for an agent that dials `endpoints`, as the variables that other programs read too describe it:
    /// `HTTPS_PROXY` names the HTTP proxy to go through, and `NO_PROXY` the hosts to reach without it. They're set for a
    /// whole machine, perhaps for those other programs, so an HTTP proxy the agent can't use is ignored, with a warning if
    /// it would have been used.
    pub(crate) fn from_vars(vars: impl Fn(&str) -> Option<String>, endpoints: &[Address]) -> Self {
        // The capitals are read first, as Go's programs do
        let var = |names: [&'static str; 2]| {
            names.into_iter().find_map(|name| Some((name, vars(name).filter(|value| !value.trim().is_empty())?)))
        };
        let no_proxy = NoProxy::new(var(["NO_PROXY", "no_proxy"]).map(|(_, list)| list).unwrap_or_default());
        let http_proxy = var(["HTTPS_PROXY", "https_proxy"]).and_then(|(name, url)| match HttpProxy::parse(&url) {
            Ok(http_proxy) => Some(http_proxy),
            Err(problem) => {
                if !endpoints.iter().all(|endpoint| no_proxy.covers(endpoint)) {
                    warn!("Ignoring {name}, so the agent connects to its proxy directly: {problem}");
                }
                None
            }
        });
        Self { tcp: Tcp::default(), http_proxy, no_proxy }
    }

    #[cfg(test)]
    pub(crate) fn is_proxied(&self, to: &Address) -> bool {
        self.http_proxy_for(to).is_some()
    }

    #[cfg(test)]
    pub(crate) fn over(self, tcp: Tcp) -> Self {
        Self { tcp, ..self }
    }

    fn http_proxy_for(&self, to: &Address) -> Option<&HttpProxy> {
        self.http_proxy.as_ref().filter(|_| !self.no_proxy.covers(to))
    }
}

impl Dial for Network {
    fn dial(&self, to: &Address, untried: &Untried) -> Dialing {
        let http_proxy = self.http_proxy_for(to).cloned();
        let (tcp, to, untried) = (self.tcp.clone(), to.clone(), untried.clone());
        Box::pin(async move {
            let tcp = match http_proxy {
                None => tcp.connect(&to, &untried).await?,
                Some(http_proxy) => match within(TUNNEL_LIMIT, tcp.tunnel(&http_proxy, &to, &untried)).await {
                    Ok(tcp) => tcp,
                    Err(cause) => return Err(ThroughHttpProxy { address: http_proxy.address, cause }.into()),
                },
            };
            Ok(Box::new(tcp) as Box<dyn Io>)
        })
    }
}

impl Tcp {
    async fn connect(&self, to: &Address, untried: &Untried) -> Result<TcpStream, BoxError> {
        let addresses = match untried.take() {
            Some(addresses) => addresses,
            None => self.look_up(to.host.clone()).await?,
        };
        let resolved = addresses.clone();
        let resolver = service_fn(move |_: Name| ready(Ok::<_, io::Error>(resolved.clone().into_iter())));
        let mut connector = HttpConnector::new_with_resolver(resolver);
        connector.set_nodelay(true);
        // Which it divides among them
        let shares = untried.share_of(addresses.len()).saturating_mul(addresses.len() as u32);
        connector.set_connect_timeout(Some(self.limit.min(shares)));
        let tcp = connector.call(to.uri("http")).await?.into_inner();
        untried.keep_rest(addresses, tcp.peer_addr()?.ip());
        Ok(tcp)
    }

    /// The addresses of `name`, found on a thread of its own, since a DNS server may not answer.
    async fn look_up(&self, name: String) -> Result<Vec<SocketAddr>, BoxError> {
        let lookup = self.lookup.clone();
        Ok(on_own_thread("proxy-lookup", move || lookup(&name))?.await??)
    }

    /// Connects to the HTTP proxy `through`, and asks it, with HTTP CONNECT, for a tunnel to `to`, whose name it looks up.
    ///
    /// hyper-util has a tunnel too, but it drops what comes right behind the HTTP proxy's answer, which can be the start of
    /// what the agent's proxy says: without TLS, that one speaks as soon as it's connected.
    async fn tunnel(&self, through: &HttpProxy, to: &Address, untried: &Untried) -> Result<TcpStream, BoxError> {
        let mut tcp = self.connect(&through.address, untried).await?;
        let login = through.login.as_ref().map(|login| format!("Proxy-Authorization: {login}\r\n")).unwrap_or_default();
        tcp.write_all(format!("CONNECT {to} HTTP/1.1\r\nHost: {to}\r\n{login}\r\n").as_bytes()).await?;
        let status = within(untried.share(), status_of_answer(&mut tcp)).await?;
        if status.split(' ').nth(1).is_some_and(|code| code.starts_with('2')) {
            return Ok(tcp);
        }
        // Its other addresses would say the same
        untried.take();
        Err(format!("it answered {status:?}").into())
    }
}

/// What `asked` gives, or that there was no answer by the `limit`, as text.
async fn within<T>(limit: Duration, asked: impl Future<Output = Result<T, BoxError>>) -> Result<T, BoxError> {
    timeout(limit, asked).await.unwrap_or_else(|_| Err(format!("no answer in {limit:?}").into()))
}

/// The first line of what an HTTP proxy answers, having read all of the answer, but nothing of what comes next.
async fn status_of_answer(tcp: &mut TcpStream) -> Result<String, BoxError> {
    let mut answer = Vec::new();
    while !answer.ends_with(b"\r\n\r\n") {
        if answer.len() == MAX_ANSWER {
            return Err("its answer is too long".into());
        }
        answer.push(tcp.read_u8().await?);
    }
    Ok(String::from_utf8_lossy(&answer).lines().next().unwrap_or_default().to_owned())
}

/// The most of an HTTP proxy's answer the agent reads.
const MAX_ANSWER: usize = 8192;

/// Why the agent didn't get through the network's HTTP proxy, which the cause doesn't name.
#[derive(Debug)]
struct ThroughHttpProxy {
    address: Address,
    cause: BoxError,
}

impl fmt::Display for ThroughHttpProxy {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "through the HTTP proxy {}", self.address)
    }
}

impl std::error::Error for ThroughHttpProxy {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        Some(&*self.cause)
    }
}

/// Runs `work`, which may hang, on a thread of its own, and gives where its answer comes. One of tokio's blocking threads
/// won't do: a runtime waits for those as it shuts down, so `work` could keep the program from exiting.
pub(crate) fn on_own_thread<T: Send + 'static>(
    name: &str,
    work: impl FnOnce() -> T + Send + 'static,
) -> io::Result<oneshot::Receiver<T>> {
    let (answer, answered) = oneshot::channel();
    thread::Builder::new().name(name.to_owned()).spawn(move || {
        let _ = answer.send(work());
    })?;
    Ok(answered)
}

/// The HTTP proxy that is the way out of the network.
#[derive(Clone)]
struct HttpProxy {
    address: Address,
    /// The `Proxy-Authorization` to log in with
    login: Option<String>,
}

impl HttpProxy {
    /// The HTTP proxy `url` names, as `http://user:password@host:port`, all but the host optional, or why it can't be
    /// used. An `@` left as it is in the password is the password's, as the last one ends it. The problem never quotes the
    /// URL: in one with no `@`, the password is where the port is.
    fn parse(url: &str) -> Result<Self, String> {
        let (scheme, authority) = url.trim().split_once("://").unwrap_or(("http", url.trim()));
        if !scheme.eq_ignore_ascii_case("http") {
            return Err("the agent reaches an HTTP proxy only over http://".to_owned());
        }
        let (login, address) = match authority.rsplit_once('@') {
            Some((login, address)) => (Some(login), address),
            None => (None, authority),
        };
        let address = address.strip_suffix('/').unwrap_or(address);
        // In a URL with its host left out, this is the login
        let address = Address::parse(address, 80)
            .map_err(|_| "it isn't a URL such as http://host:port or http://user:password@host:port")?;
        Ok(Self { address, login: login.map(basic_auth).transpose()? })
    }
}

/// The header's value that logs in with `login`, a URL's `user:password`, each percent-encoded.
fn basic_auth(login: &str) -> Result<String, String> {
    let (user, password) = login.split_once(':').unwrap_or((login, ""));
    let mut decoded: Vec<u8> = percent_decode_str(user).collect();
    if decoded.contains(&b':') {
        return Err("it has a ':' in its user name, which HTTP Basic auth can't send".to_owned());
    }
    decoded.push(b':');
    decoded.extend(percent_decode_str(password));
    Ok(format!("Basic {}", BASE64_STANDARD.encode(decoded)))
}

/// The hosts `NO_PROXY` lists, which are dialed directly, read as the JVM agent reads them (`NoProxy.kt`), which is as
/// Go's programs do. This machine always is one. No name is looked up, so a range holds only a host given as an address.
struct NoProxy(Vec<(String, Option<u16>)>);

impl NoProxy {
    fn new(list: String) -> Self {
        // An entry that can't be read covers nothing
        let entry = |entry: &str| {
            let (host, port) = split_address(entry).filter(|(host, _)| !host.is_empty())?;
            let port = match port {
                Some(port) => Some(port_number(port)?),
                None => None,
            };
            Some((host.to_owned(), port))
        };
        // A value from a file or a YAML block ends in a line break
        let separator = |c: char| c == ',' || c.is_ascii_whitespace();
        Self(list.to_lowercase().split(separator).filter_map(entry).collect())
    }

    fn covers(&self, to: &Address) -> bool {
        let host = to.host.to_lowercase();
        let host = host.strip_suffix('.').unwrap_or(&host);
        let address = ip_address(host);
        host == "localhost"
            || address.is_some_and(|address| address.is_loopback())
            || self
                .0
                .iter()
                .any(|(entry, port)| port.is_none_or(|port| port == to.port) && entry_covers(entry, host, address))
    }
}

/// Whether an entry of `NO_PROXY` covers `host`, whose `address` is `None` when it's a name.
fn entry_covers(entry: &str, host: &str, address: Option<IpAddr>) -> bool {
    let suffix = entry.strip_prefix('*').unwrap_or(entry);
    match address {
        _ if entry == "*" => true,
        Some(address) => match entry.split_once('/') {
            Some((network, bits)) => in_range(address, network, bits),
            None => ip_address(entry) == Some(address),
        },
        None if suffix.starts_with('.') => host.ends_with(suffix),
        None => host.strip_suffix(suffix).is_some_and(|rest| rest.is_empty() || rest.ends_with('.')),
    }
}

/// Whether `address` has the first `bits` bits of `network`; false for a range that isn't one.
fn in_range(address: IpAddr, network: &str, bits: &str) -> bool {
    let (Some(network), Ok(bits)) = (ip_address(network), bits.parse::<u32>()) else { return false };
    // Any bit the two differ in is past the first ones
    match (address, network) {
        (IpAddr::V4(a), IpAddr::V4(b)) => bits <= 32 && (a.to_bits() ^ b.to_bits()).leading_zeros() >= bits,
        (IpAddr::V6(a), IpAddr::V6(b)) => bits <= 128 && (a.to_bits() ^ b.to_bits()).leading_zeros() >= bits,
        _ => false,
    }
}

/// `text` as an IP address without its zone, an IPv4 one written as IPv6 being the same.
fn ip_address(text: &str) -> Option<IpAddr> {
    let address = text.split_once('%').map_or(text, |(address, _zone)| address);
    IpAddr::from_str(address).ok().map(|address| address.to_canonical())
}
