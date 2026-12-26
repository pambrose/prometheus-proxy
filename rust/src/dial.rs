//! How the agent reaches a proxy: at its address, or through the network's HTTP proxy.

use std::{
    fmt,
    future::ready,
    io,
    net::{IpAddr, Ipv6Addr, SocketAddr, ToSocketAddrs},
    pin::Pin,
    str::FromStr,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering::SeqCst},
    },
    task::{Context, Poll},
    thread,
    time::Duration,
    vec,
};

use base64::prelude::*;
use http::Uri;
use hyper_util::{
    client::legacy::connect::{HttpConnector, dns::Name},
    rt::TokioIo,
};
use percent_encoding::percent_decode_str;
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    net::TcpStream,
    sync::{Notify, oneshot},
};
use tower_service::Service;
use tracing::warn;

use crate::config::env_var;

/// An error whose type matters to nobody.
pub(crate) type BoxError = Box<dyn std::error::Error + Send + Sync>;

pub(crate) type BoxFuture<T> = Pin<Box<dyn Future<Output = T> + Send>>;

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
        if self.host.contains(':') {
            write!(f, "[{}]:{}", self.host, self.port)
        } else {
            write!(f, "{}:{}", self.host, self.port)
        }
    }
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

pub(crate) type Dialing = BoxFuture<Result<Box<dyn Io>, BoxError>>;

/// What the agent connects with.
pub(crate) trait Dial: Send + Sync {
    fn dial(&self, to: &Address) -> Dialing;
}

/// Makes a gRPC channel's connections. A channel dials again by itself, at its next call, once its connection drops or
/// takes no more calls. A proxy, or nginx before it, can say it takes no more, with the open streams going on, when a
/// connection is old.
pub(crate) struct Dialer {
    dial: Arc<dyn Dial>,
    to: Address,
    redials: Arc<Redials>,
    has_dialed: bool,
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

impl Dialer {
    pub(crate) fn new(dial: Arc<dyn Dial>, to: Address, redials: Arc<Redials>) -> Self {
        Self { dial, to, redials, has_dialed: false }
    }
}

impl Service<Uri> for Dialer {
    type Response = TokioIo<Box<dyn Io>>;
    type Error = BoxError;
    type Future = BoxFuture<Result<Self::Response, Self::Error>>;

    fn poll_ready(&mut self, _: &mut Context<'_>) -> Poll<Result<(), Self::Error>> {
        Poll::Ready(Ok(()))
    }

    fn call(&mut self, _: Uri) -> Self::Future {
        if self.has_dialed && !self.redials.are_allowed.load(SeqCst) {
            self.redials.refused.notify_one();
            return Box::pin(ready(Err("the connection to the proxy takes no more calls".into())));
        }
        self.has_dialed = true;
        let dialing = self.dial.dial(&self.to);
        Box::pin(async move { Ok(TokioIo::new(dialing.await?)) })
    }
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
    /// The network as the environment describes it, for an agent that dials `endpoints`.
    pub(crate) fn from_env(endpoints: &[Address]) -> Self {
        Self::from_vars(env_var, endpoints)
    }

    /// The network as the variables that other programs read too describe it: `HTTPS_PROXY` names the HTTP proxy to go
    /// through, and `NO_PROXY` the hosts to reach without it. They're set for a whole machine, perhaps for those other
    /// programs, so an HTTP proxy the agent can't use is ignored, with a warning if it would have been used.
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
    fn dial(&self, to: &Address) -> Dialing {
        let http_proxy = self.http_proxy_for(to).cloned();
        let (tcp, to) = (self.tcp.clone(), to.clone());
        Box::pin(async move {
            let tcp = match http_proxy {
                None => tcp.connect(&to).await?,
                Some(HttpProxy { address, login }) => match tcp.tunnel(&address, login, &to).await {
                    Ok(tcp) => tcp,
                    Err(cause) => return Err(ThroughHttpProxy { address, cause }.into()),
                },
            };
            Ok(Box::new(tcp) as Box<dyn Io>)
        })
    }
}

impl Tcp {
    async fn connect(&self, to: &Address) -> Result<TcpStream, BoxError> {
        let mut connector = HttpConnector::new_with_resolver(Resolver(self.lookup.clone()));
        connector.set_nodelay(true);
        connector.set_connect_timeout(Some(self.limit));
        Ok(connector.call(to.uri("http")).await?.into_inner())
    }

    /// Connects to the HTTP proxy at `through`, and asks it, with HTTP CONNECT, for a tunnel to `to`, whose name it looks
    /// up.
    ///
    /// hyper-util has a tunnel too, but it drops what comes right behind the HTTP proxy's answer, which can be the start of
    /// what the agent's proxy says: without TLS, that one speaks as soon as it's connected.
    async fn tunnel(&self, through: &Address, login: Option<String>, to: &Address) -> Result<TcpStream, BoxError> {
        let mut tcp = self.connect(through).await?;
        let login = login.map(|login| format!("Proxy-Authorization: {login}\r\n")).unwrap_or_default();
        tcp.write_all(format!("CONNECT {to} HTTP/1.1\r\nHost: {to}\r\n{login}\r\n").as_bytes()).await?;
        let mut answer = Vec::new();
        while !answer.ends_with(b"\r\n\r\n") {
            if answer.len() == MAX_ANSWER {
                return Err("its answer is too long".into());
            }
            // One at a time, so what comes next stays unread
            answer.push(tcp.read_u8().await?);
        }
        let answer = String::from_utf8_lossy(&answer);
        let status = answer.lines().next().unwrap_or_default();
        match status.split(' ').nth(1) {
            Some(code) if code.starts_with('2') => Ok(tcp),
            _ => Err(format!("it answered {status:?}").into()),
        }
    }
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

/// Looks names up, each on a thread of its own, since a DNS server may not answer.
#[derive(Clone)]
struct Resolver(Arc<Lookup>);

impl Service<Name> for Resolver {
    type Response = vec::IntoIter<SocketAddr>;
    type Error = io::Error;
    type Future = BoxFuture<io::Result<Self::Response>>;

    fn poll_ready(&mut self, _: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(Ok(()))
    }

    fn call(&mut self, name: Name) -> Self::Future {
        let lookup = self.0.clone();
        let resolved = on_own_thread("proxy-lookup", move || lookup(name.as_str()));
        Box::pin(async move { Ok(resolved?.await.map_err(io::Error::other)??.into_iter()) })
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
            Some((host.to_owned(), port.map(port_number).map_or(Some(None), |port| port.map(Some))?))
        };
        Self(list.to_lowercase().split([',', ' ', '\t']).filter_map(entry).collect())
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

/// `text` as an IP address, an IPv4 one written as IPv6 being the same.
fn ip_address(text: &str) -> Option<IpAddr> {
    IpAddr::from_str(text).ok().map(|address| address.to_canonical())
}
