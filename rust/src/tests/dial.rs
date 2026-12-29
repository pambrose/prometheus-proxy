use std::{
    collections::HashMap,
    io,
    net::{IpAddr, Ipv4Addr, Ipv6Addr},
    sync::{Arc, Mutex, mpsc},
    time::{Duration, Instant},
};

use base64::prelude::*;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt, copy_bidirectional},
    net::TcpListener,
    runtime,
    task::JoinHandle,
    time::timeout,
};
use tonic::transport::Uri;
use tower::Service;

use super::{
    log::Log,
    proxy::{self, FIRST, FakeProxy, SECOND, page, read_to_call, serving_metrics},
};
use crate::{
    Agent,
    agent::Known,
    connection::Connection,
    dial::{Address, Dial, Network, Redials, Tcp, Untried, dialer},
};

fn address(host: &str, port: u16) -> Address {
    Address { host: host.to_owned(), port }
}

fn network(vars: &[(&str, &str)], endpoints: &[Address]) -> Network {
    let vars: HashMap<_, _> = vars.iter().copied().collect();
    Network::from_vars(|name| vars.get(name).map(|value| value.to_string()), endpoints)
}

/// Whether an agent dials `host` directly, on port 50051, with `NO_PROXY` set to `no_proxy`.
fn covers(no_proxy: &str, host: &str) -> bool {
    let to = address(host, 50051);
    !network(&[("HTTPS_PROXY", "http://squid"), ("NO_PROXY", no_proxy)], &[]).is_proxied(&to)
}

// The table is NoProxyTest.kt's, so one value means the same to every agent
#[test]
fn no_proxy_is_read_as_the_jvm_agent_does() {
    for host in ["localhost", "LOCALHOST", "localhost.", "127.0.0.1", "127.9.9.9", "::1", "::ffff:127.0.0.1"] {
        assert!(covers("", host), "{host}");
    }
    for (list, host, want) in [
        ("", "proxy.example.com", false),
        ("", "10.0.0.5", false),
        ("", "localhost.example.com", false),
        ("", "fd00::1", false),
        ("example.com", "example.com", true),
        ("Example.COM", "Proxy.example.com", true),
        ("example.com", "proxy.example.com.", true),
        ("example.com", "notexample.com", false),
        ("example.com", "example.com.evil.net", false),
        (".example.com", "proxy.example.com", true),
        (".example.com", "example.com", false),
        ("*.example.com", "proxy.example.com", true),
        ("*.example.com", "example.com", false),
        ("*", "proxy.example.com", true),
        ("*", "10.0.0.5", true),
        ("10.0.0.5", "10.0.0.5", true),
        ("10.0.0.5", "10.0.0.50", false),
        ("10.0.0.0/8", "10.200.3.4", true),
        ("10.0.0.0/8", "11.0.0.1", false),
        ("10.1.2.3/8", "10.200.3.4", true),
        ("192.168.4.0/22", "192.168.7.255", true),
        ("192.168.4.0/22", "192.168.8.0", false),
        ("0.0.0.0/0", "8.8.8.8", true),
        ("10.0.0.5/32", "10.0.0.5", true),
        ("10.0.0.5/32", "10.0.0.4", false),
        ("fd00::/8", "fd12::1", true),
        ("fd00::/8", "fe80::1", false),
        ("::/0", "fe80::1", true),
        ("FD00::1", "fd00:0::1", true),
        ("10.0.0.0/8", "proxy.example.com", false),
        ("0.0.0.0/0", "fd00::1", false),
        ("example.com:50051", "proxy.example.com", true),
        ("example.com:443", "proxy.example.com", false),
        ("[fd00::1]:50051", "fd00::1", true),
        ("[fd00::1]:443", "fd00::1", false),
        ("a.net, example.com ,b.net", "example.com", true),
        ("a.net example.com", "example.com", true),
        (",, ,", "example.com", false),
        ("example.com:port,[fd00::1,10.0.0.0/99,10.0.0.0/x,junk/8", "10.0.0.1", false),
        ("example.com:port,b.net", "b.net", true),
        ("example.com\n", "proxy.example.com", true),
        ("example.com\r\n", "proxy.example.com", true),
        ("*\n", "proxy.example.com", true),
        ("a.net,\nexample.com", "proxy.example.com", true),
        ("a.net\nexample.com\nb.net", "proxy.example.com", true),
        ("10.0.0.0/8\n", "10.200.3.4", true),
        ("example.com:50051\n", "example.com", true),
        ("\n", "example.com", false),
    ] {
        assert_eq!(covers(list, host), want, "NO_PROXY={list:?}, {host}");
    }
}

#[test]
fn https_proxy_names_the_way_out() {
    let to = address("proxy.example.com", 50051);
    for (name, vars, want) in [
        ("unset", &[][..], false),
        ("blank", &[("HTTPS_PROXY", " ")], false),
        ("capitals", &[("HTTPS_PROXY", "http://squid:3128")], true),
        ("small letters", &[("https_proxy", "http://squid:3128")], true),
        ("no scheme or port", &[("HTTPS_PROXY", "squid")], true),
        ("a login", &[("HTTPS_PROXY", "HTTP://user:p%40ss@squid:3128/")], true),
        ("another variable", &[("HTTP_PROXY", "http://squid:3128")], false),
        ("covered in small letters", &[("HTTPS_PROXY", "http://squid"), ("no_proxy", "example.com")], false),
    ] {
        let log = Log::capture();
        assert_eq!(network(vars, std::slice::from_ref(&to)).is_proxied(&to), want, "{name}");
        assert_eq!(log.text(), "", "{name}");
    }
}

// It's set for a whole machine, perhaps for other programs, so the agent goes on without it
#[test]
fn an_https_proxy_the_agent_cannot_use_is_ignored_with_a_warning() {
    let to = address("proxy.example.com", 50051);
    for value in [
        "https://squid:3128",
        "socks5://squid",
        "http://",
        "http://squid:port",
        "http://squid:0",
        "http://squid/secret",
        // What a URL has after its host would be left out, the port with it
        "http://squid#secret:3128",
        "http://squid?secret:3128",
        "http://us%3Aer:secret@squid",
        "secret with spaces",
        // With its host left out
        "http://user:secret:3128",
        "user:secret:3128",
    ] {
        let log = Log::capture();
        let network = network(&[("https_proxy", value)], std::slice::from_ref(&to));
        assert!(!network.is_proxied(&to), "{value}");
        assert!(log.count("WARN") == 1 && log.count("https_proxy") == 1, "{value}: {}", log.text());
        assert!(!log.text().contains("secret"), "{value}: the log has the password: {}", log.text());

        // An endpoint no HTTP proxy is used for makes it no news
        let log = Log::capture();
        self::network(&[("https_proxy", value)], &[address("localhost", 50051)]);
        assert_eq!(log.text(), "", "{value}");
    }
}

/// An HTTP proxy that answers one request with `answer`, then says what comes through. It gives the request.
async fn http_proxy(answer: &'static str) -> (u16, JoinHandle<io::Result<String>>) {
    let listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let serving = tokio::spawn(async move {
        let (mut client, _) = listener.accept().await?;
        let mut request = String::new();
        while !request.ends_with("\r\n\r\n") {
            request.push(client.read_u8().await?.into());
        }
        // At once, as a proxy that speaks first can have it
        client.write_all(format!("{answer}tunneled").as_bytes()).await?;
        Ok(request)
    });
    (port, serving)
}

#[tokio::test]
async fn the_agent_tunnels_through_the_http_proxy() {
    let (port, serving) = http_proxy("HTTP/1.1 200 OK\r\n\r\n").await;
    // The HTTP proxy looks up the name, which this machine can't
    let to = address("proxy.invalid", 50051);
    let vars = format!("http://user:p%40ss:word@127.0.0.1:{port}");
    let mut tunnel = network(&[("HTTPS_PROXY", &vars)], &[]).dial(&to, &Untried::default()).await.unwrap();

    let mut through = [0; 8];
    tunnel.read_exact(&mut through).await.unwrap();
    assert_eq!(&through, b"tunneled");
    let request = serving.await.unwrap().unwrap();
    assert!(request.starts_with("CONNECT proxy.invalid:50051 HTTP/1.1\r\n"), "{request}");
    let login = BASE64_STANDARD.encode("user:p@ss:word");
    assert!(request.contains(&format!("Proxy-Authorization: Basic {login}\r\n")), "{request}");
}

#[tokio::test]
async fn an_http_proxy_that_refuses_is_named() {
    let (port, _serving) = http_proxy("HTTP/1.1 407 Proxy Authentication Required\r\n\r\n").await;
    let vars = format!("http://user:secret@127.0.0.1:{port}");
    let network = network(&[("HTTPS_PROXY", &vars)], &[]);
    let error = network.dial(&address("proxy.invalid", 50051), &Untried::default()).await.err().expect("it connected");
    let shown = crate::log::describe(&*error);
    assert!(shown.contains(&format!("the HTTP proxy 127.0.0.1:{port}")) && shown.contains("407"), "{shown}");
    assert!(!shown.contains("secret"), "{shown}");
}

#[tokio::test]
async fn an_http_proxys_endless_answer_is_given_up_on() {
    let endless: &str = Box::leak(format!("HTTP/1.1 200 OK\r\nX: {}", "x".repeat(1_000_000)).into_boxed_str());
    let (port, _serving) = http_proxy(endless).await;
    let network = network(&[("HTTPS_PROXY", &format!("http://127.0.0.1:{port}"))], &[]);
    let error = network.dial(&address("proxy.invalid", 50051), &Untried::default()).await.err().expect("it connected");
    assert!(crate::log::describe(&*error).contains("too long"), "{error}");
}

/// A network on which every name has these addresses.
fn network_of(limit: Duration, lookup: impl Fn() -> Vec<IpAddr> + Send + Sync + 'static) -> Network {
    network_with(&[], limit, lookup)
}

fn network_with(
    vars: &[(&str, &str)],
    limit: Duration,
    lookup: impl Fn() -> Vec<IpAddr> + Send + Sync + 'static,
) -> Network {
    let lookup = Arc::new(move |_: &str| Ok(lookup().into_iter().map(|address| (address, 0).into()).collect()));
    network(vars, &[]).over(Tcp { lookup, limit })
}

// One that drops packets, as a firewall has it, mustn't use up the time to try the next
#[tokio::test]
async fn an_address_that_does_not_answer_leaves_time_for_the_next() {
    let listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
    // The first is one of those kept for documentation, where nothing is
    let addresses = || vec![[192, 0, 2, 1].into(), [127, 0, 0, 1].into()];
    let network = network_of(Duration::from_millis(500), addresses);
    let to = address("proxy.example.com", listener.local_addr().unwrap().port());
    timeout(Duration::from_secs(10), network.dial(&to, &Untried::default()))
        .await
        .expect("it still dials the first")
        .unwrap();
}

/// This machine's two addresses, each listening on one port, which is the third.
async fn both_addresses() -> (TcpListener, TcpListener, u16) {
    loop {
        let v4 = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let port = v4.local_addr().unwrap().port();
        if let Ok(v6) = TcpListener::bind(("::1", port)).await {
            return (v6, v4, port);
        }
    }
}

fn both() -> Vec<IpAddr> {
    vec![Ipv6Addr::LOCALHOST.into(), Ipv4Addr::LOCALHOST.into()]
}

/// Where no proxy is, so that a connection is closed: at once, or as the first call comes.
const NOWHERE: &str = "nowhere:1";
const HANGS_UP: &str = "hangs-up:1";

/// Passes each connection to `listener` on to the proxy at `to`, if there is one.
async fn pass_on(listener: TcpListener, network: proxy::Network, to: &'static str) {
    loop {
        let (mut tcp, _) = listener.accept().await.unwrap();
        if let Ok(mut proxy) = network.dial(&Address::parse(to, 1).unwrap(), &Untried::default()).await {
            tokio::spawn(async move { copy_bidirectional(&mut tcp, &mut proxy).await });
        } else if to == HANGS_UP {
            read_to_call(&mut tcp).await;
        }
    }
}

/// Why an attempt at the agent's proxy `proxy` failed, if it did.
async fn attempt(agent: &Agent, proxy: usize) -> Option<String> {
    let mut known = Known::of(agent.proxies.len(), agent.paths.len());
    Connection::open(agent, proxy, &mut known).await.err().map(|ended| ended.reason.to_string())
}

// TCP's part can work where TLS's or gRPC's then fails, as at a load balancer with nothing behind it
#[tokio::test]
async fn an_attempt_goes_on_to_a_names_next_address_until_one_answers() {
    for (case, first, second, asked, failure) in [
        ("the first closes", NOWHERE, Some(FIRST), 2, None),
        ("the first hangs up", HANGS_UP, Some(FIRST), 2, None),
        ("both close", NOWHERE, Some(NOWHERE), 2, Some("")),
        ("nothing listens at the second", NOWHERE, None, 1, Some("")),
        ("the first answers, with an error", SECOND, Some(FIRST), 1, Some("502")),
    ] {
        let proxies = proxy::Network::new();
        let _good = FakeProxy::start(&proxies, FIRST);
        let bad = FakeProxy::start(&proxies, SECOND);
        bad.state().gateway = Box::new(|_| Some(page(502)));
        let (v6, v4, port) = both_addresses().await;
        tokio::spawn(pass_on(v6, proxies.clone(), first));
        match second {
            Some(second) => _ = tokio::spawn(pass_on(v4, proxies.clone(), second)),
            None => drop(v4),
        }
        let agent = serving_metrics().proxy(format!("proxy.example.com:{port}")).build().unwrap();
        let agent = agent.dialing(network_of(Duration::from_secs(20), both));
        let failed = attempt(&agent, 0).await;
        assert_eq!(proxies.dials(), asked, "{case}: {failed:?}");
        assert_eq!(failed.is_some(), failure.is_some(), "{case}: {failed:?}");
        // What went wrong at the first, not that nothing listens at the second
        let failed = failed.unwrap_or_default();
        assert!(failed.contains(failure.unwrap_or_default()) && !failed.contains("refused"), "{case}: {failed}");
    }
}

/// An HTTP proxy that has the proxy at [`FIRST`] behind it under the name "backup", and no other.
async fn serve_http(listener: TcpListener, proxies: proxy::Network) {
    loop {
        let (mut tcp, _) = listener.accept().await.unwrap();
        let mut asked = [0; 1024];
        let read = tcp.read(&mut asked).await.unwrap();
        if !asked[..read].starts_with(b"CONNECT backup:") {
            tcp.write_all(b"HTTP/1.1 502 Bad Gateway\r\n\r\n").await.unwrap();
            continue;
        }
        tcp.write_all(b"HTTP/1.1 200 OK\r\n\r\n").await.unwrap();
        let mut proxy = proxies.dial(&address("10.0.0.1", 50051), &Untried::default()).await.unwrap();
        tokio::spawn(async move { copy_bidirectional(&mut tcp, &mut proxy).await });
    }
}

// An address of the HTTP proxy's that answers has done its part, whatever became of the proxy the agent asked for
#[tokio::test]
async fn a_proxy_that_is_down_does_not_count_against_the_http_proxy() {
    for (is_first, closed) in [(true, 0), (false, 4)] {
        let (v6, v4, port) = both_addresses().await;
        let (good, bad) = if is_first { (v6, v4) } else { (v4, v6) };
        let (behind, nothing) = (proxy::Network::new(), proxy::Network::new());
        let _backup = FakeProxy::start(&behind, FIRST);
        tokio::spawn(serve_http(good, behind));
        tokio::spawn(pass_on(bad, nothing.clone(), NOWHERE));
        let http_proxy = format!("http://squid:{port}");
        let network = network_with(&[("HTTPS_PROXY", &http_proxy)], Duration::from_secs(20), both);
        let agent = serving_metrics().proxy("primary:1").proxy("backup:1").build().unwrap().dialing(network);
        for _ in 0..2 {
            attempt(&agent, 0).await.expect("it connected to a proxy that is down");
            assert_eq!(attempt(&agent, 1).await, None, "{is_first}");
        }
        assert_eq!(nothing.dials(), closed, "{is_first}");
    }
}

// A channel dials again by itself, long after the attempt that made it
#[tokio::test]
async fn another_connection_can_be_to_any_of_a_names_addresses() {
    let (v6, _v4, port) = both_addresses().await;
    let dial = Arc::new(network_of(Duration::from_secs(20), both));
    let redials = Arc::<Redials>::default();
    redials.allow();
    let mut dialer = dialer(dial, address("proxy.example.com", port), Untried::default(), redials);
    for _ in 0..3 {
        dialer.call(Uri::from_static("http://unused")).await.unwrap();
        timeout(Duration::from_secs(5), v6.accept()).await.expect("it isn't to the first").unwrap();
    }
}

// Which a proxy listens at, and none can be found at
#[tokio::test]
async fn an_address_that_is_connected_to_as_another_is_tried_once() {
    let listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let nothing = proxy::Network::new();
    tokio::spawn(pass_on(listener, nothing.clone(), NOWHERE));
    let agent = serving_metrics().proxy(format!("0.0.0.0:{port}")).build().unwrap();
    let agent = agent.dialing(network(&[], &[]));
    let failed = timeout(Duration::from_secs(10), attempt(&agent, 0)).await.expect("it goes on for ever");
    assert!(failed.is_some());
    assert_eq!(nothing.dials(), 1);
}

// tokio waits for its blocking tasks as a runtime ends, so a lookup mustn't be one
#[test]
fn a_lookup_that_hangs_does_not_keep_the_program_from_ending() {
    let started = Instant::now();
    let (release, released) = mpsc::channel::<()>();
    let released = Mutex::new(released);
    let network = network_of(Duration::from_secs(20), move || {
        let _ = released.lock().unwrap().recv_timeout(Duration::from_secs(10));
        vec![]
    });
    let runtime = runtime::Builder::new_multi_thread().worker_threads(1).enable_all().build().unwrap();
    runtime.block_on(async {
        let dialing = network.dial(&address("proxy.example.com", 50051), &Untried::default());
        assert!(timeout(Duration::from_millis(100), dialing).await.is_err());
    });
    drop(runtime);
    assert!(started.elapsed() < Duration::from_secs(5), "took {:?}", started.elapsed());
    drop(release);
}

#[tokio::test]
async fn a_name_is_looked_up_and_dialed() {
    let listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
    let to = address("localhost", listener.local_addr().unwrap().port());
    network(&[], &[]).dial(&to, &Untried::default()).await.unwrap();
    listener.accept().await.unwrap();
}
