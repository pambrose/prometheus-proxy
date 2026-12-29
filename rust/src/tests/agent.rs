use std::{
    collections::HashSet,
    future::{pending, ready},
    pin::pin,
    sync::{
        Arc, Barrier, Mutex,
        atomic::{AtomicUsize, Ordering::SeqCst},
        mpsc,
    },
    thread,
    time::{self, Duration},
};

use futures_util::FutureExt;
use h2::Reason;
use tokio::{
    io::{AsyncReadExt, copy_bidirectional, duplex},
    runtime,
    time::Instant,
};
use tonic::{
    Code, Status,
    codegen::http::HeaderMap,
    metadata::MetadataMap,
    transport::{Identity, ServerTlsConfig},
};
use tracing::Level;

use super::{
    Agent, Metrics, Path, Tls,
    log::Log,
    proxy::{
        Beat, CHUNKS, FIRST, FakeProxy, NOTICES, Network, REQUESTS, RESPONSES, Running, SECOND, THIRD, at, connected,
        elapse, nginx, one_proxy, page, reset, run_agent, run_dialing, secs, serving_metrics, until, up, with_paths,
    },
    result::{body_of, random_bytes, unzipped},
    tls::{CA, SERVER},
};
use crate::{
    agent::Known,
    connection::{Connection, answer_to},
    dial::{Address, Dial, Dialing},
    paths::MAX_ASKED_AT_ONCE,
    pb::{PathNotice, PathRejectionCause, RegisterPathRequest, ScrapeRequest, chunked_scrape_response::ChunkOneOf},
    result::CHUNK_SIZE,
};

fn scrape(scrape_id: i64, path: &str) -> ScrapeRequest {
    ScrapeRequest { scrape_id, path: path.to_owned(), ..Default::default() }
}

fn unavailable() -> Status {
    Status::unavailable("going away")
}

#[tokio::test(start_paused = true)]
async fn the_agent_says_who_it_is() {
    let (network, proxy, settings) = one_proxy();
    let settings = settings.proxy(SECOND).token("secret").consolidated(true);
    let agent = network.run(settings.path(Path::new("/other", up).label("team", "a"))).await;

    let registered = proxy.state().agents.remove(0);
    assert_eq!((registered.agent_id.as_str(), registered.agent_name.as_str()), ("7", "orders"));
    assert!(!registered.host_name.is_empty() && !registered.launch_id.is_empty() && registered.consolidated);
    assert_eq!(
        (registered.proxy_endpoints.as_slice(), registered.current_endpoint_index),
        (&[FIRST, SECOND].map(str::to_owned)[..], 0)
    );
    // It takes keepalives and path notices, and has no dashboard, so the proxy mustn't take it to
    assert!(registered.stream_keepalives && registered.path_notices && !registered.dashboard_relay);

    let paths = proxy.paths();
    let other = RegisterPathRequest {
        agent_id: "7".to_owned(),
        path: "other".to_owned(),
        labels: r#"{"team":"a"}"#.to_owned(),
        target_url: "in-process".to_owned(),
        path_source: "STATIC".to_owned(),
        reclaim: false,
    };
    assert_eq!((paths.len(), &paths[1].1), (2, &other));

    elapse(secs(6)).await;
    for call in ["connectAgent", "registerAgent", REQUESTS, NOTICES, RESPONSES, CHUNKS, "sendHeartBeat"] {
        assert_eq!(proxy.times_of(call).len(), 1, "{call}");
    }
    assert_eq!(proxy.calls_without_token("secret"), Vec::<&str>::new());
    agent.assert_connected_to(FIRST);
    assert!(!agent.stop().await.text().contains("secret"));
}

// A proxy whose transport filter is off, as behind nginx, takes another call to connect, and refuses the one for a proxy
// whose filter is on
#[tokio::test(start_paused = true)]
async fn the_agent_finds_out_whether_a_proxys_transport_filter_is_off() {
    let (network, proxy, settings) = one_proxy();
    proxy.state().filter_off = true;
    let agent = network.run(settings).await;
    assert_eq!(proxy.state().agents[0].agent_id, "7");
    // It remembers, since a proxy logs and counts each call it refuses
    elapse(secs(4)).await;
    proxy.end(REQUESTS, Ok(()));
    elapse(Duration::ZERO).await;
    assert_eq!((proxy.times_of("registerAgent"), proxy.times_of("connectAgent")), (at(&[0, 4]), at(&[0])));
    // Until the proxy restarts with its filter on
    proxy.state().filter_off = false;
    elapse(secs(4)).await;
    proxy.end(REQUESTS, Ok(()));
    elapse(Duration::ZERO).await;
    assert_eq!(proxy.times_of("registerAgent"), at(&[0, 4, 8]));
    assert_eq!(network.dials(), 3, "both calls go on one connection");
    assert!(!agent.stop().await.text().contains("the filter is"));
}

#[tokio::test(start_paused = true)]
async fn a_connect_refused_for_another_reason_is_not_made_the_other_way() {
    let (network, proxy, settings) = one_proxy();
    proxy.state().connect_error = Some(Status::unauthenticated("a bad token"));
    let agent = network.run(settings).await;
    elapse(secs(3)).await;
    assert_eq!(proxy.times_of("connectAgent"), at(&[0, 3]));
    assert!(proxy.times_of("connectAgentWithTransportFilterDisabled").is_empty());
    let log = agent.stop().await;
    assert!(log.text().contains("connectAgent") && log.text().contains("a bad token"), "{}", log.text());
}

#[tokio::test(start_paused = true)]
async fn the_agent_fails_over_between_proxies_with_the_filter_on_and_off() {
    let (network, first, settings) = one_proxy();
    let second = FakeProxy::start(&network, SECOND);
    second.state().filter_off = true;
    first.state().refusal = "not welcome".to_owned();
    let agent = network.run(settings.proxy(SECOND)).await;
    elapse(secs(3)).await;
    agent.assert_connected_to(SECOND);
    let other_calls = [&first, &second].map(|proxy| proxy.times_of("connectAgentWithTransportFilterDisabled").len());
    assert_eq!(other_calls, [0, 1]);
}

#[tokio::test(start_paused = true)]
async fn an_agent_id_the_agent_cannot_take_fails_the_attempt() {
    for id in [" ", "", &"7".repeat(65), "7\n8", "7\u{202e}8", "7\u{2028}8"] {
        let (network, proxy, settings) = one_proxy();
        // Where the ID comes in a message, which can hold any of these; a header can't
        proxy.state().filter_off = true;
        proxy.state().agent_id = id.to_owned();
        let agent = network.run(settings).await;
        assert!(proxy.times_of("registerAgent").is_empty(), "{id:?}");
        proxy.state().agent_id = "é".repeat(64);
        elapse(secs(3)).await;
        assert_eq!(proxy.times_of("registerAgent"), at(&[3]), "{id:?}: {}", agent.log.text());
    }
}

#[tokio::test(start_paused = true)]
async fn scrapes_are_answered() {
    let (network, proxy, settings) = one_proxy();
    let large = random_bytes(CHUNK_SIZE * 2);
    let given = large.clone();
    let agent = network.run(settings.path(Path::new("large", move |_| Ok(Metrics::new("a/b", given.clone()))))).await;
    // A keepalive is no scrape
    proxy.scrape(ScrapeRequest { keepalive: true, ..Default::default() });
    proxy.scrape(scrape(41, "metrics"));
    proxy.scrape(scrape(42, "large"));
    until(|| proxy.state().responses.len() == 1 && proxy.state().chunks.len() == 5).await;

    let answer = proxy.state().responses.remove(0).1;
    assert_eq!((answer.scrape_id, answer.agent_id.as_str(), body_of(&answer).as_slice()), (41, "7", &b"up 1\n"[..]));
    let mut zipped = Vec::new();
    for (_, message) in proxy.state().chunks.drain(..) {
        match message.chunk_one_of.unwrap() {
            ChunkOneOf::Header(header) => {
                assert_eq!((header.header_scrape_id, header.header_agent_id.as_str()), (42, "7"))
            }
            ChunkOneOf::Chunk(chunk) => zipped.extend_from_slice(&chunk.chunk_bytes),
            ChunkOneOf::Summary(_) => {}
        }
    }
    assert_eq!(unzipped(&zipped), large);
    agent.stop().await;
}

#[tokio::test(start_paused = true)]
async fn only_so_many_scrapes_run_at_once() {
    let (network, proxy, _) = one_proxy();
    let (together, now, most) = (Barrier::new(3), AtomicUsize::new(0), Arc::new(AtomicUsize::new(0)));
    let at_most = most.clone();
    // None returns before three have come
    let source = move |_: &crate::Scrape| {
        at_most.fetch_max(now.fetch_add(1, SeqCst) + 1, SeqCst);
        together.wait();
        thread::sleep(Duration::from_millis(5));
        now.fetch_sub(1, SeqCst);
        Ok(Metrics::text(""))
    };
    let settings = Agent::builder().proxy(FIRST).max_concurrent_scrapes(3).path(Path::new("metrics", source));
    let _agent = network.run(settings).await;
    (0..9).for_each(|id| proxy.scrape(scrape(id, "metrics")));
    until(|| proxy.state().responses.len() == 9).await;
    assert_eq!(most.load(SeqCst), 3);
}

// The rest stay with the proxy, and out of the program's memory. A scrape's time runs from when the agent took it, so
// those it had taken time out with the one that hangs, and the others find its path stuck.
#[tokio::test(start_paused = true)]
async fn only_so_many_scrapes_wait_for_another() {
    let (network, proxy, _) = one_proxy();
    let (release, hung) = mpsc::channel::<()>();
    let hung = Mutex::new(hung);
    let source = move |_: &crate::Scrape| {
        let _ = hung.lock().unwrap().recv();
        Ok(Metrics::text(""))
    };
    let settings = Agent::builder().proxy(FIRST).max_concurrent_scrapes(1).path(Path::new("metrics", source));
    let _agent = network.run(settings).await;
    (0..200).for_each(|id| proxy.scrape(scrape(id, "metrics")));
    elapse(secs(60)).await;
    let answers = |status| proxy.state().responses.iter().filter(|(_, answer)| answer.status_code == status).count();
    assert_eq!((answers(408), answers(503)), (1 + 64, 200 - 1 - 64));
    drop(release);
}

#[tokio::test(start_paused = true)]
async fn each_response_stream_sends_keepalives_when_quiet() {
    let (network, proxy, settings) = one_proxy();
    proxy.state().keepalive_millis = 10_000;
    let _agent = network.run(settings).await;
    elapse(secs(14)).await;
    proxy.scrape(scrape(1, "metrics"));
    until(|| proxy.state().responses.len() == 2).await;
    elapse(secs(17)).await;

    let state = proxy.state();
    let responses: Vec<_> = state.responses.iter().map(|(at, response)| (*at, response.keepalive)).collect();
    assert_eq!(responses, [(secs(10), true), (secs(14), false), (secs(24), true)]);
    // The other stream's result doesn't keep this one open
    let chunks: Vec<_> =
        state.chunks.iter().map(|(at, chunk)| (*at, chunk.keepalive, chunk.chunk_one_of.is_none())).collect();
    assert_eq!(chunks, [10, 20, 30].map(|at| (secs(at), true, true)));
}

// A connection can go with nothing to say so while the heartbeats, over a newer one, are answered
#[tokio::test(start_paused = true)]
async fn a_stream_that_goes_quiet_ends_the_connection() {
    for quiet in [REQUESTS, NOTICES, "neither"] {
        let (network, proxy, settings) = one_proxy();
        proxy.state().keepalive_millis = 30_000;
        let agent = network.run(settings).await;
        for _ in 0..5 {
            elapse(secs(29)).await;
            if quiet != REQUESTS {
                proxy.scrape(ScrapeRequest { keepalive: true, ..Default::default() });
            }
            if quiet != NOTICES {
                proxy.notify(PathNotice::default());
            }
        }
        let is_quiet = quiet != "neither";
        assert_eq!(proxy.times_of("registerAgent"), at(if is_quiet { &[0, 90] } else { &[0] }), "{quiet}");
        let said = format!(r#"error="the proxy sent nothing in 90s, not even a keepalive" during="{quiet}""#);
        assert_eq!(agent.log.text().contains(&said), is_quiet, "{}", agent.log.text());
    }
}

// A proxy that asks for none would take one for a result, and sends none, so its streams can be quiet for ever
#[tokio::test(start_paused = true)]
async fn no_keepalives_unless_the_proxy_asks() {
    let (network, proxy, settings) = one_proxy();
    let _agent = network.run(settings).await;
    elapse(secs(3600)).await;
    assert_eq!(proxy.times_of("sendHeartBeat").len(), 720);
    let state = proxy.state();
    assert_eq!((state.responses.len(), state.chunks.len(), state.agents.len()), (0, 0, 1));
}

#[tokio::test(start_paused = true)]
async fn a_keepalive_interval_no_clock_can_hold_is_a_long_one() {
    for millis in [i64::MAX, i64::MIN, -1] {
        let (network, proxy, settings) = one_proxy();
        proxy.state().keepalive_millis = millis;
        let agent = network.run(settings).await;
        elapse(secs(60)).await;
        agent.assert_connected_to(FIRST);
        assert_eq!((proxy.state().responses.len(), network.dials()), (0, 1), "{millis}");
    }
}

#[tokio::test(start_paused = true)]
async fn a_heartbeat_goes_after_five_seconds_of_quiet() {
    let (network, proxy, settings) = one_proxy();
    // A stream's keepalives aren't word from the agent: the proxy evicts one that sends only those
    proxy.state().keepalive_millis = 2000;
    let _agent = network.run(settings).await;
    elapse(secs(12)).await;
    proxy.scrape(scrape(1, "metrics"));
    until(|| proxy.state().responses.iter().any(|(_, response)| !response.keepalive)).await;
    elapse(secs(6)).await;
    assert_eq!(proxy.times_of("sendHeartBeat"), at(&[5, 10, 17]));
}

#[tokio::test(start_paused = true)]
async fn an_agent_the_proxy_no_longer_knows_connects_again() {
    let (network, proxy, settings) = one_proxy();
    proxy.state().beat = Box::new(|_| Beat::Unknown);
    let _agent = network.run(settings).await;
    elapse(secs(6)).await;
    assert_eq!(proxy.times_of("registerAgent"), at(&[0, 5]));
    let state = proxy.state();
    assert_eq!(state.agents[0].launch_id, state.agents[1].launch_id);
    drop(state);
    assert_eq!(proxy.paths().len(), 2);
}

#[tokio::test(start_paused = true)]
async fn three_heartbeats_that_fail_in_a_row_end_the_connection() {
    for (failure, failures, registrations) in [
        (Beat::Fails, 2, at(&[0])),
        (Beat::Fails, 3, at(&[0, 15])),
        (Beat::Unanswered, 2, at(&[0])),
        (Beat::Unanswered, 3, at(&[0, 20])),
    ] {
        let (network, proxy, settings) = one_proxy();
        // Two that fail, one that doesn't, and two more aren't three in a row
        proxy.state().beat = Box::new(move |count| {
            let fails = count <= failures || (failures == 2 && [4, 5].contains(&count));
            if fails { failure } else { Beat::Valid }
        });
        let _agent = network.run(settings).await;
        elapse(secs(45)).await;
        assert_eq!(proxy.times_of("registerAgent"), registrations, "{failures}");
    }
}

// A heartbeat waits behind a result that a slow link is still taking, and shows nothing by failing
#[tokio::test(start_paused = true)]
async fn a_heartbeat_that_fails_while_results_go_out_does_not_count() {
    let (network, proxy, settings) = one_proxy();
    proxy.state().beat = Box::new(|_| Beat::Unanswered);
    let _agent = network.run(settings).await;
    // Each during a heartbeat
    for id in 1..=10 {
        elapse(secs(7)).await;
        proxy.scrape(scrape(id, "metrics"));
        until(|| proxy.state().responses.len() == id as usize).await;
    }
    // The last goes out during the heartbeat of 68 seconds, so the three after that are the ones in a row
    elapse(secs(21)).await;
    assert_eq!(proxy.times_of("registerAgent"), at(&[0, 90]));
}

#[tokio::test(start_paused = true)]
async fn the_end_of_any_stream_ends_the_connection() {
    for stream in [REQUESTS, NOTICES, RESPONSES, CHUNKS] {
        for how in [Ok(()), Err(unavailable())] {
            let (network, proxy, settings) = one_proxy();
            let agent = network.run(settings).await;
            elapse(secs(4)).await;
            proxy.end(stream, how.clone());
            elapse(Duration::ZERO).await;
            assert_eq!(proxy.times_of("registerAgent"), at(&[0, 4]), "{stream} {how:?}");
            assert_eq!(network.dials(), 2, "each attempt has a connection of its own");
            let said = if how.is_ok() { "the proxy ended the stream" } else { "going away" };
            assert!(agent.log.text().contains(said) && agent.log.text().contains(stream), "{}", agent.log.text());
        }
    }
}

/// A proxy that tells each connection, after 20 seconds, that it takes no more calls on it, as nginx does to one that is
/// an hour old. The streams that are open go on.
fn retiring_connections(network: &Network) -> FakeProxy {
    FakeProxy::start_as(network, FIRST, |server| server.max_connection_age(secs(20)))
}

// Behind a reverse proxy, a call names its agent, so it can go on any connection
#[tokio::test(start_paused = true)]
async fn an_agent_whose_connection_is_retired_goes_on_over_another() {
    let network = Network::new();
    let proxy = retiring_connections(&network);
    proxy.state().filter_off = true;
    let agent = network.run(serving_metrics().proxy(FIRST)).await;
    elapse(secs(200)).await;
    assert_eq!((proxy.times_of("registerAgent"), agent.log.count("WARN")), (at(&[0]), 0), "{}", agent.log.text());
    // The first call after each of the 10, which is how the channel learns of it, goes out again
    assert_eq!((proxy.times_of("sendHeartBeat").len(), network.dials()), (40, 1 + 10));
    proxy.scrape(scrape(1, "metrics"));
    until(|| proxy.state().responses.len() == 1).await;
}

// With its transport filter on, a proxy knows an agent by its connection, so the agent has to register on another
#[tokio::test(start_paused = true)]
async fn an_agent_whose_only_connection_is_retired_connects_again() {
    let network = Network::new();
    let proxy = retiring_connections(&network);
    let agent = network.run(serving_metrics().proxy(FIRST)).await;
    elapse(secs(19)).await;
    // At 19, 23, 27, and so on, so that no heartbeat is due, and only the path's call can tell
    for id in 0..6 {
        proxy.scrape(scrape(id, "metrics"));
        until(|| proxy.state().responses.len() == id as usize + 1).await;
        if id == 2 {
            assert_eq!(proxy.times_of("registerAgent"), at(&[0]), "the open streams go on");
            proxy.notify(crate::pb::PathNotice { path: "metrics".to_owned(), ..Default::default() });
        }
        elapse(secs(4)).await;
    }
    assert_eq!((proxy.times_of("registerAgent"), network.dials()), (at(&[0, 27]), 2), "{}", agent.log.text());
    agent.assert_connected_to(FIRST);
    // An idle one's heartbeats tell
    elapse(secs(20)).await;
    assert_eq!((proxy.times_of("registerAgent").len(), network.dials()), (3, 3), "{}", agent.log.text());
}

// The path's call that the connection no longer takes fails the attempt, and the agent starts over on another
#[tokio::test(start_paused = true)]
async fn a_connection_retired_as_the_agent_registers_says_so() {
    let network = Network::new();
    let proxy = retiring_connections(&network);
    proxy.hold_answers_to_paths(true);
    // One more than it asks for at once
    let agent = network.run(with_paths(serving_metrics().proxy(FIRST), MAX_ASKED_AT_ONCE + 1)).await;
    elapse(secs(25)).await;
    proxy.hold_answers_to_paths(false);
    elapse(Duration::ZERO).await;
    let said = r#"error="the connection takes no more calls""#;
    assert_eq!((agent.log.count("WARN"), agent.log.count(said)), (1, 1), "{}", agent.log.text());
    assert_eq!(proxy.times_of("registerAgent"), at(&[0, 25]));
    let asked = [vec![0; MAX_ASKED_AT_ONCE], vec![25; MAX_ASKED_AT_ONCE + 1]].concat();
    assert_eq!((proxy.times_of("registerPath"), network.dials()), (at(&asked), 2));
    agent.assert_connected_to(FIRST);
}

// The channel finds out that its connection is gone only once the call is on its way
#[tokio::test(start_paused = true)]
async fn a_call_that_meets_the_end_of_its_connection_says_so() {
    let network = Network::new();
    let _proxy = FakeProxy::start(&network, FIRST);
    let (agents, mut between) = duplex(64 * 1024);
    let agents = Mutex::new(Some(agents));
    let dial = move |_: &Address| connected(agents.lock().unwrap().take().expect("the agent dialed again"));
    let agent = serving_metrics().proxy(FIRST).build().unwrap().dialing(dial);
    let mut proxys = network.dial(&Address::parse(FIRST, 1).unwrap()).await.unwrap();
    let mut known = Known::of(1, 1);
    let opened = tokio::select! {
        opened = Connection::open(&agent, 0, &mut known) => opened,
        ended = copy_bidirectional(&mut between, &mut proxys) => panic!("the connection ended: {ended:?}"),
    };
    let Ok((connection, _)) = opened else { panic!("the agent didn't connect") };
    let request = RegisterPathRequest::default();
    let call = connection.call(request, |mut client, request| async move { client.register_path(request).await });
    let mut call = pin!(answer_to("registerPath", call));
    assert!(call.as_mut().now_or_never().is_none());
    drop(between);
    let ended = call.await.map_or_else(|ended| ended.reason.to_string(), |_| "answered".to_owned());
    assert_eq!(ended, "the connection takes no more calls");
}

// nginx takes 1,000 requests on a connection, and an agent makes one for each path. Whichever call is one too many goes
// out again, over another connection.
#[tokio::test(start_paused = true)]
async fn an_agent_connects_wherever_nginx_retires_its_connection() {
    // Its calls for its ID, two at first, to register itself and its path, and for its four streams; and, with more
    // paths, several calls at once, on one connection after another
    for (requests, paths) in (2..=9).map(|requests| (requests, 1)).chain([(25, 100)]) {
        let network = Network::new();
        let proxy = FakeProxy::start(&network, FIRST);
        proxy.state().filter_off = true;
        let dial = move |to: &Address| {
            let (dialing, (agents, nginxs)) = (network.dial(to), duplex(64 * 1024));
            tokio::spawn(async move { nginx(nginxs, dialing.await.unwrap(), requests).await });
            connected(agents)
        };
        let settings = with_paths(serving_metrics().proxy(FIRST), paths);
        let agent = run_agent(settings.build().unwrap().dialing(dial), Log::capture()).await;
        elapse(secs(60)).await;
        assert_eq!(proxy.times_of("registerAgent"), at(&[0]), "{requests}: {}", agent.log.text());
        assert_eq!(proxy.paths().len(), paths, "each path is asked for once, wherever the call goes");
        assert_eq!((proxy.times_of("sendHeartBeat").len(), agent.log.count("WARN")), (12, 0), "{requests}");
        for id in [1, 2] {
            proxy.scrape(scrape(id, "metrics"));
            until(|| proxy.state().responses.len() == id as usize).await;
        }
    }
}

/// An error whose details, which are base64, aren't.
fn malformed() -> Status {
    let mut headers = HeaderMap::new();
    headers.insert("grpc-status-details-bin", "!!!".parse().unwrap());
    Status::with_metadata(Code::Unavailable, "going away", MetadataMap::from_headers(headers))
}

// tonic panics on one it's given
#[tokio::test(start_paused = true)]
async fn an_agent_outlives_an_error_it_cannot_read() {
    let (network, proxy, settings) = one_proxy();
    proxy.state().connect_error = Some(malformed());
    let agent = network.run(settings).await;
    proxy.state().connect_error = None;
    elapse(secs(3)).await;
    agent.assert_connected_to(FIRST);
    // And in a stream's trailers
    proxy.end(REQUESTS, Err(malformed()));
    elapse(secs(3)).await;
    agent.assert_connected_to(FIRST);
    assert_eq!(agent.stop().await.count("going away"), 2);
}

// The channel dials by itself, so it would hold on to the connection, even once the agent has stopped
#[tokio::test(start_paused = true)]
async fn a_connection_that_nothing_answers_on_is_given_up() {
    let network = Network::new();
    let tls = ServerTlsConfig::new().identity(Identity::from_pem(SERVER.0, SERVER.1));
    let proxy =
        FakeProxy::start_as(&network, FIRST, |server| server.max_connection_age(secs(20)).tls_config(tls).unwrap());
    proxy.state().filter_off = true;
    let trusted = Tls::new().ca_certificate(CA).server_name("foo.test.google.fr");
    let (silent, dialed) = mpsc::channel();
    // Connects once, and after that to something that takes a connection and never says a word on it
    let dial = move |to: &Address| {
        if network.dials() == 0 {
            return network.dial(to);
        }
        let (ours, theirs) = duplex(64 * 1024);
        silent.send(theirs).unwrap();
        connected(ours)
    };
    let agent = serving_metrics().proxy(FIRST).tls(trusted).build().unwrap().dialing(dial);
    // The heartbeats at 25 and 30 seconds are the first the old connection doesn't take
    agent.run(tokio::time::sleep(secs(32))).await;
    let mut other_end = dialed.try_recv().expect("the agent didn't dial again");
    let mut sent = Vec::new();
    assert!(other_end.read_to_end(&mut sent).now_or_never().is_none(), "the dial has ended already");
    elapse(secs(31)).await;
    assert!(other_end.read_to_end(&mut sent).now_or_never().is_some(), "the connection is still open");
}

/// A dial that fails with an error whose text is `said`.
fn failed(said: String) -> Dialing {
    Box::pin(ready(Err(said.into())))
}

// Such as an HTTP proxy that asks for a login, and then doesn't tunnel to the port
#[tokio::test(start_paused = true)]
async fn another_reason_it_cannot_connect_is_a_warning_at_once() {
    let said = Arc::new(Mutex::new("it answered 407"));
    let saying = said.clone();
    let agent = run_dialing(move |_| failed(saying.lock().unwrap().to_string())).await;
    elapse(secs(60)).await;
    *said.lock().unwrap() = "it answered 403";
    elapse(secs(60)).await;
    let counts = [407, 403].map(|code| agent.log.count(&format!("it answered {code}")));
    assert_eq!(counts, [1, 1], "{}", agent.log.text());
}

#[tokio::test(start_paused = true)]
async fn a_reason_that_is_never_the_same_does_not_flood_the_log() {
    let count = AtomicUsize::new(0);
    let agent = run_dialing(move |_| failed(format!("it answered {}", count.fetch_add(1, SeqCst)))).await;
    elapse(secs(9 * 60)).await;
    assert_eq!(agent.log.count("WARN"), 5);
}

// As a port forwarder with nothing behind it closes one
#[tokio::test(start_paused = true)]
async fn a_connection_closed_at_once_says_so() {
    let agent = run_dialing(|_| {
        let (ours, mut theirs) = duplex(64 * 1024);
        tokio::spawn(async move { theirs.read(&mut [0; 24]).await });
        connected(ours)
    });
    let log = agent.await.log;
    assert_eq!(log.count("the connection was closed as soon as it was made"), 1, "{}", log.text());
}

// nginx refuses a call that comes before the agent has answered its settings, if it's set to read little of a call's body
#[tokio::test(start_paused = true)]
async fn a_call_refused_unhandled_is_made_again() {
    let (network, proxy, settings) = one_proxy();
    let mut refused = HashSet::new();
    proxy.state().gateway =
        Box::new(move |call| refused.insert(call.to_owned()).then(|| reset(Reason::REFUSED_STREAM)));
    let agent = network.run(settings).await;
    agent.assert_connected_to(FIRST);
    elapse(secs(10)).await;
    assert_eq!((network.dials(), agent.log.count("WARN")), (1, 0), "{}", agent.log.text());
    assert_eq!([REQUESTS, NOTICES, RESPONSES, CHUNKS].map(|call| proxy.times_of(call).len()), [1; 4]);
}

#[tokio::test(start_paused = true)]
async fn a_call_is_made_again_only_if_it_was_refused_and_not_for_ever() {
    for (call, reason, times) in [
        ("connectAgent", Reason::REFUSED_STREAM, 3),
        ("registerAgent", Reason::REFUSED_STREAM, 3),
        // The proxy may have done something for it
        ("connectAgent", Reason::INTERNAL_ERROR, 1),
        ("registerAgent", Reason::CANCEL, 1),
    ] {
        let (network, proxy, settings) = one_proxy();
        let calls = Arc::new(AtomicUsize::new(0));
        let made = calls.clone();
        proxy.state().gateway = Box::new(move |called| {
            (called == call).then(|| {
                made.fetch_add(1, SeqCst);
                reset(reason)
            })
        });
        let agent = network.run(settings).await;
        assert_eq!((calls.load(SeqCst), network.dials()), (times, 1), "{call} {reason}");
        assert_eq!(agent.log.count(&reason.to_string()), 1, "{call}: {}", agent.log.text());
    }
}

#[tokio::test(start_paused = true)]
async fn a_page_in_place_of_an_answer_is_logged_as_its_status() {
    let (network, proxy, settings) = one_proxy();
    proxy.state().gateway = Box::new(|_| Some(page(502)));
    let log = network.run(settings).await.log;
    assert_eq!((log.count("Unavailable"), log.count("502")), (1, 1), "{}", log.text());
}

// So that the next attempt after one that failed is at another of its name's addresses
#[tokio::test(start_paused = true)]
async fn the_agent_notes_whether_it_registered_over_each_connection() {
    struct Noting(Network, Arc<Mutex<Vec<(String, bool)>>>);
    impl Dial for Noting {
        fn dial(&self, to: &Address) -> Dialing {
            self.0.dial(to)
        }

        fn note(&self, to: &Address, has_registered: bool) {
            self.1.lock().unwrap().push((to.to_string(), has_registered));
        }
    }
    let network = Network::new();
    let proxy = FakeProxy::start(&network, SECOND);
    let noted = Arc::<Mutex<Vec<_>>>::default();
    let agent = serving_metrics().proxy(FIRST).proxy(SECOND).build().unwrap();
    let _agent = run_agent(agent.dialing(Noting(network, noted.clone())), Log::capture()).await;
    let expect = |want: &[(&str, bool)]| {
        let noted = noted.lock().unwrap();
        assert_eq!(noted.iter().map(|(to, how)| (to.as_str(), *how)).collect::<Vec<_>>(), want);
    };
    elapse(secs(60)).await;
    expect(&[(FIRST, false)]); // The second one's connection goes on
    proxy.end(REQUESTS, Ok(()));
    elapse(Duration::ZERO).await;
    expect(&[(FIRST, false), (SECOND, true), (FIRST, false)]);
}

/// An agent whose results wait for a proxy that doesn't read them.
async fn waiting_to_send() -> (Network, FakeProxy, Running) {
    let (network, proxy, _) = one_proxy();
    proxy.state().stalled = true;
    // More than the proxy's side of a stream holds unread
    let large = random_bytes(3_000_000);
    let agent = Agent::builder()
        .proxy(FIRST)
        .path(Path::new("metrics", move |_| Ok(Metrics::new("a/b", large.clone()))))
        .build()
        .unwrap()
        .dialing(network.clone());
    let source = agent.paths[0].source.clone();
    let agent = run_agent(agent, Log::capture()).await;
    // The first's result waits for the proxy to read, and the second's for the first's
    let idle = Arc::strong_count(&source);
    [1, 2].map(|id| proxy.scrape(scrape(id, "metrics")));
    until(|| Arc::strong_count(&source) == idle + 2).await;
    // Each thread has the source until its result is made
    until(|| Arc::strong_count(&source) == idle).await;
    elapse(secs(20)).await;
    // Results that weren't made in time would have failed by now
    assert!(proxy.state().responses.is_empty(), "nothing waits to be sent: {:?}", proxy.state().responses);
    (network, proxy, agent)
}

#[tokio::test(start_paused = true)]
async fn a_send_that_waits_ends_with_its_stream() {
    let (_, proxy, agent) = waiting_to_send().await;
    proxy.end(CHUNKS, Err(unavailable()));
    elapse(Duration::ZERO).await;
    assert_eq!(proxy.times_of("registerAgent"), at(&[0, 20]));
    assert!(agent.log.text().contains("going away"), "{}", agent.log.text());
}

#[tokio::test(start_paused = true)]
async fn a_send_that_waits_ends_with_the_agent() {
    let (_, _, agent) = waiting_to_send().await;
    agent.stop().await;
}

// Every attempt is a new connection: a gRPC channel that is kept dials again as it likes
#[tokio::test(start_paused = true)]
async fn the_agent_tries_every_three_seconds_for_as_long_as_it_takes() {
    let network = Network::new();
    let agent = network.run(serving_metrics().proxy(FIRST)).await;
    elapse(secs(3600)).await;
    assert_eq!(network.dials(), 1201);
    let _proxy = FakeProxy::start(&network, FIRST);
    elapse(secs(3)).await;
    agent.assert_connected_to(FIRST);
}

#[tokio::test(start_paused = true)]
async fn a_connection_that_drops_at_once_is_still_paced() {
    let (network, proxy, settings) = one_proxy();
    let _agent = network.run(settings).await;
    for _ in 0..3 {
        proxy.end(REQUESTS, Ok(()));
        elapse(secs(3)).await;
    }
    assert_eq!(proxy.times_of("registerAgent"), at(&[0, 3, 6, 9]));
}

#[tokio::test(start_paused = true)]
async fn the_agent_fails_over_through_its_proxies_in_order() {
    let network = Network::new();
    // The first is down, and the second refuses the agent
    let (backup, third) = (FakeProxy::start(&network, SECOND), FakeProxy::start(&network, THIRD));
    backup.state().refusal = "not welcome".to_owned();
    let agent = network.run(serving_metrics().proxy(FIRST).proxy(SECOND).proxy(THIRD)).await;
    assert_eq!((agent.status.is_connected(), agent.status.proxy_endpoint()), (false, SECOND));
    elapse(secs(6)).await;
    agent.assert_connected_to(THIRD);
    assert_eq!(third.state().agents[0].current_endpoint_index, 2);
}

// The proxies are an order of preference, so an agent that loses one starts again from the first, not from the next
#[tokio::test(start_paused = true)]
async fn a_dropped_connection_goes_back_to_the_first_proxy() {
    let network = Network::new();
    let (backup, third) = (FakeProxy::start(&network, SECOND), FakeProxy::start(&network, THIRD));
    let agent = network.run(serving_metrics().proxy(FIRST).proxy(SECOND).proxy(THIRD)).await;
    elapse(secs(3)).await;
    let first = FakeProxy::start(&network, FIRST);
    elapse(secs(60)).await;
    agent.assert_connected_to(SECOND);
    backup.end(REQUESTS, Ok(()));
    elapse(Duration::ZERO).await;
    agent.assert_connected_to(FIRST);
    assert_eq!([&first, &third].map(|proxy| proxy.times_of("connectAgent").len()), [1, 0]);
}

#[tokio::test(start_paused = true)]
async fn a_call_the_proxy_never_answers_ends_the_attempt() {
    let (network, proxy, settings) = one_proxy();
    proxy.hold_answers_to_paths(true);
    let _agent = network.run(settings).await;
    elapse(secs(35)).await;
    assert_eq!(proxy.times_of("registerAgent"), at(&[0, 30]));
}

#[tokio::test(start_paused = true)]
async fn a_registration_that_fails_ends_the_attempt() {
    for unknown in [false, true] {
        let (network, proxy, settings) = one_proxy();
        if unknown {
            proxy.answer_paths(PathRejectionCause::InvalidAgent);
        } else {
            proxy.fail_paths(Some(Status::internal("no")));
        }
        let agent = network.run(settings).await;
        assert!(!agent.status.is_connected());
        assert_eq!(agent.log.count("refused a path"), 0, "{}", agent.log.text());
        proxy.fail_paths(None);
        proxy.accept_paths();
        elapse(secs(3)).await;
        agent.assert_connected_to(FIRST);
    }
}

/// A dial that nothing answers.
fn unanswered(_: &Address) -> Dialing {
    Box::pin(pending())
}

#[tokio::test(start_paused = true)]
async fn stopping_is_prompt() {
    // Between attempts
    let agent = Network::new().run(serving_metrics().proxy(FIRST)).await;
    elapse(secs(1)).await;
    assert_eq!(agent.stop().await.count("The agent stopped"), 1);

    // As it dials
    let started = Instant::now();
    serving_metrics().proxy(FIRST).build().unwrap().dialing(unanswered).run(tokio::time::sleep(secs(1))).await;
    assert_eq!(started.elapsed(), secs(1));
}

#[tokio::test(start_paused = true)]
async fn a_dial_nothing_answers_ends_the_attempt() {
    let log = Log::capture();
    let agent = serving_metrics().proxy(FIRST).proxy(SECOND).build().unwrap().dialing(unanswered);
    let status = agent.status();
    tokio::spawn(agent.run(std::future::pending::<()>()));
    elapse(secs(29)).await;
    assert_eq!(status.proxy_endpoint(), FIRST);
    elapse(secs(1)).await;
    assert_eq!(status.proxy_endpoint(), SECOND);
    assert!(log.text().contains("30s"), "{}", log.text());
}

// tokio waits for its blocking tasks as a runtime ends, so a source that hangs mustn't be one
#[test]
fn a_source_that_hangs_does_not_keep_the_program_from_ending() {
    let started = time::Instant::now();
    let runtime = runtime::Builder::new_multi_thread().worker_threads(1).enable_all().build().unwrap();
    let (tell, called) = mpsc::channel();
    let (release, released) = mpsc::channel::<()>();
    let released = Mutex::new(released);
    let source = move |_: &crate::Scrape| {
        let _ = tell.send(());
        let _ = released.lock().unwrap().recv();
        Ok(Metrics::text(""))
    };
    let dropped = runtime.block_on(async {
        let (network, proxy, _) = one_proxy();
        let agent = Agent::builder().proxy(FIRST).path(Path::new("metrics", source)).build().unwrap().dialing(network);
        let status = agent.status();
        let running = tokio::spawn(agent.run(std::future::pending::<()>()));
        until(|| !proxy.times_of(REQUESTS).is_empty()).await;
        proxy.scrape(scrape(1, "metrics"));
        until(|| called.try_recv().is_ok()).await;
        assert!(status.is_connected());
        // As good as stopping it
        running.abort();
        let _ = running.await;
        status
    });
    assert!(!dropped.is_connected());
    drop(runtime);
    assert!(started.elapsed() < secs(10), "took {:?}", started.elapsed());
    drop(release);
}

// An agent tries every 3 seconds, so a proxy that's down for a day would fill the log with one line
#[tokio::test(start_paused = true)]
async fn a_failure_that_repeats_is_a_warning_once_in_ten_minutes() {
    let (network, proxy, settings) = one_proxy();
    proxy.state().refusal = "not welcome".to_owned();
    let agent = network.run(settings.proxy(SECOND).proxy(THIRD)).await;
    elapse(secs(25 * 60)).await;
    let log = agent.stop().await;
    // The other two are down
    assert_eq!((log.count("not welcome"), log.count("connection refused")), (3, 6), "{}", log.text());
}

// An agent whose token doesn't allow its only path connects every 3 seconds, and is refused each time
#[tokio::test(start_paused = true)]
async fn a_path_refused_on_every_connection_is_a_warning_once_in_ten_minutes() {
    let (network, proxy, settings) = one_proxy();
    proxy.state().path_cause = Box::new(|path| match path {
        "metrics" => PathRejectionCause::NotAuthorized,
        _ => PathRejectionCause::InvalidPath,
    });
    let agent = network.run(settings.path(Path::new("other", up))).await;
    elapse(secs(25 * 60)).await;
    let log = agent.stop().await;
    assert_eq!((log.count("NOT_AUTHORIZED"), log.count("INVALID_PATH")), (3, 3), "{}", log.text());
}

#[tokio::test(start_paused = true)]
async fn another_failure_is_a_warning_at_once() {
    let (network, proxy, settings) = one_proxy();
    proxy.state().refusal = "not welcome".to_owned();
    proxy.answer_paths(PathRejectionCause::NotAuthorized);
    let agent = network.run(settings).await;
    proxy.state().refusal.clear();
    elapse(secs(3)).await;
    proxy.answer_paths(PathRejectionCause::InvalidPath);
    elapse(secs(3)).await;
    let log = agent.stop().await;
    for said in ["not welcome", "the proxy refused every path", "NOT_AUTHORIZED", "INVALID_PATH"] {
        assert_eq!(log.count(said), 1, "{said}: {}", log.text());
    }
}

// The proxy stops answering the agent's heartbeats, and then no longer knows it
#[tokio::test(start_paused = true)]
async fn a_call_that_fails_in_another_way_is_a_warning_at_once() {
    let (network, proxy, settings) = one_proxy();
    proxy.state().beat = Box::new(|count| if count <= 3 { Beat::Fails } else { Beat::Unknown });
    let agent = network.run(settings).await;
    elapse(secs(60)).await;
    let log = agent.stop().await;
    for said in ["3 heartbeats in a row failed", "the proxy no longer knows the agent"] {
        assert_eq!(log.count(said), 1, "{said}: {}", log.text());
    }
}

#[tokio::test(start_paused = true)]
async fn the_proxys_words_cannot_flood_the_log_or_forge_a_line() {
    let (network, proxy, settings) = one_proxy();
    proxy.state().refusal = format!("first\n INFO prometheus_proxy_agent: forged\u{1b}[31m{}", "é".repeat(500_000));
    let log = network.run(settings).await.stop().await.text();
    assert!(log.contains("forged") && log.len() < 2000, "got {} bytes: {log:.300}", log.len());
    assert!(
        !log.contains('\u{1b}') && !log.lines().any(|line| line.starts_with(" INFO prometheus_proxy_agent: forged"))
    );
}

#[tokio::test(start_paused = true)]
async fn the_proxys_words_cannot_flood_the_log_on_a_retry_either() {
    let (network, proxy, settings) = one_proxy();
    proxy.answer_paths(PathRejectionCause::PathFull);
    let agent = network.run_logging(settings, Log::capture_from(Level::DEBUG)).await;
    proxy.fail_paths(Some(Status::internal("x".repeat(5000))));
    elapse(secs(15)).await;
    let log = agent.stop().await.text();
    assert!(log.contains("xxx") && log.len() < 5000, "got {} bytes: {log:.300}", log.len());
}
