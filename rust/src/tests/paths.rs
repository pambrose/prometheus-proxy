use std::time::Duration;

use tonic::Status;

use super::{
    Path,
    proxy::{
        FIRST, FakeProxy, NOTICES, Network, REQUESTS, Running, SECOND, at, elapse, one_proxy, page, secs,
        serving_metrics, up, with_paths,
    },
};
use crate::{
    Builder,
    paths::{MAX_ASKED_AT_ONCE, is_retryable},
    pb::{PathNotice, PathRejectionCause, ScrapeRequest},
};

/// When a path the agent doesn't have is asked for in 800 seconds: after 10 twice, then double, up to 5 minutes.
const RETRIES: [u64; 7] = [10, 20, 40, 80, 160, 320, 620];

/// The notice that another agent took "metrics".
fn held(holder: &str) -> PathNotice {
    PathNotice { path: "metrics".to_owned(), held_by_agent_id: "8".to_owned(), held_by_agent_name: holder.to_owned() }
}

/// The notice that no agent serves it any more.
fn free() -> PathNotice {
    PathNotice { path: "metrics".to_owned(), ..Default::default() }
}

impl FakeProxy {
    /// What a proxy does when another agent takes "metrics": it tells the agent, and refuses it the path, saying each time
    /// who has it.
    fn take_over(&self, holder: &str) {
        let (proxy, holder) = (self.clone(), holder.to_owned());
        self.notify(held(&holder));
        self.state().path_cause = Box::new(move |_| {
            // Not from here, which has the state
            let (proxy, holder) = (proxy.clone(), holder.clone());
            tokio::spawn(async move { proxy.notify(held(&holder)) });
            PathRejectionCause::HeldByAnotherAgent
        });
    }

    /// What a proxy does when that agent leaves.
    fn leave(&self) {
        self.accept_paths();
        self.notify(free());
    }

    /// What an agent sees of a proxy that goes down, until [`welcome`](Self::welcome).
    fn turn_away(&self) {
        self.state().refusal = "going down".to_owned();
        self.end(REQUESTS, Ok(()));
    }

    fn welcome(&self) {
        self.state().refusal.clear();
    }

    /// Checks when the agent registered a path as any is, taking it from an agent that serves it, and when it asked for
    /// one only if no other agent does.
    fn assert_registered(&self, taking: &[u64], reclaiming: &[u64]) {
        let asked = |reclaim| {
            let paths = self.paths().into_iter().filter(|(_, path)| path.reclaim == reclaim);
            paths.map(|(at, _)| at).collect::<Vec<_>>()
        };
        assert_eq!((asked(false), asked(true)), (at(taking), at(reclaiming)), "(those that take the path, reclaims)");
    }
}

async fn one_agent() -> (Network, FakeProxy, Running) {
    agent_with(|settings| settings).await
}

/// An agent of the proxy at [`FIRST`].
async fn agent_with(change: impl FnOnce(Builder) -> Builder) -> (Network, FakeProxy, Running) {
    let (network, proxy, settings) = one_proxy();
    let agent = network.run(change(settings)).await;
    (network, proxy, agent)
}

#[tokio::test(start_paused = true)]
async fn a_path_another_agent_took_is_taken_back_once_it_is_free() {
    let (_network, proxy, agent) = one_agent().await;
    elapse(secs(4)).await;
    proxy.take_over("orders-2");
    elapse(secs(16)).await;
    assert!(agent.log.text().contains(r#"path="metrics" by="orders-2""#), "{}", agent.log.text());
    proxy.leave();
    elapse(secs(800)).await;
    // Tried 10 seconds after it was lost, then at once when it's free, and not again
    proxy.assert_registered(&[0], &[14, 20]);
    assert_eq!(proxy.times_of("registerAgent").len(), 1);
    agent.assert_connected_to(FIRST);
}

#[tokio::test(start_paused = true)]
async fn asking_for_a_path_puts_off_the_next_heartbeat() {
    let (_network, proxy, _agent) = one_agent().await;
    elapse(secs(3)).await;
    proxy.leave();
    elapse(secs(6)).await;
    assert_eq!(proxy.times_of("sendHeartBeat"), [secs(8)]);
}

// The proxy says nothing to an agent past the most that may wait for a path, so the agent asks now and then too
#[tokio::test(start_paused = true)]
async fn a_path_still_held_is_asked_for_less_and_less_often() {
    let (_network, proxy, agent) = one_agent().await;
    proxy.take_over("orders-2");
    elapse(secs(800)).await;
    proxy.assert_registered(&[0], &RETRIES);
    assert_eq!(agent.log.count("Another agent took"), 1, "{}", agent.log.text());
}

// Unlike a failure that repeats, each takeover is news, as when a deploy is rolled back and tried again
#[tokio::test(start_paused = true)]
async fn each_takeover_is_warned_of() {
    let (_network, proxy, agent) = one_agent().await;
    for _ in 0..2 {
        proxy.take_over("orders-2");
        elapse(secs(1)).await;
        proxy.leave();
        elapse(secs(1)).await;
    }
    assert_eq!(agent.log.count("WARN"), 2, "{}", agent.log.text());
}

// Registered as any path is, a lost one would be taken from the agent that serves it at each reconnect, and the two would
// swap it for as long as both run
#[tokio::test(start_paused = true)]
async fn a_reconnect_does_not_take_a_path_back() {
    let (_network, proxy, agent) = one_agent().await;
    elapse(secs(4)).await;
    proxy.take_over("orders-2");
    elapse(secs(1)).await;
    proxy.end(REQUESTS, Ok(()));
    elapse(secs(1)).await;
    proxy.assert_registered(&[0], &[5]);
    agent.assert_connected_to(FIRST);
    proxy.leave();
    elapse(secs(4)).await;
    proxy.assert_registered(&[0], &[5, 6]);

    // It's the agent's again, so the next connection takes it as any path
    proxy.end(REQUESTS, Ok(()));
    elapse(Duration::ZERO).await;
    proxy.assert_registered(&[0, 10], &[5, 6]);
}

// What one proxy says of a path says nothing of another, where the agent that took it may still serve it
#[tokio::test(start_paused = true)]
async fn a_path_lost_at_one_proxy_is_not_taken_back_there_once_another_gives_it() {
    // Why the other refuses it at first, and when it's asked for it
    for (cause, reclaims) in
        [(PathRejectionCause::RejectionCauseUnspecified, &[7][..]), (PathRejectionCause::PathFull, &[7, 17])]
    {
        let (network, proxy, settings) = one_proxy();
        let next = FakeProxy::start(&network, SECOND);
        next.answer_paths(cause);
        let agent = network.run(settings.proxy(SECOND)).await;
        elapse(secs(4)).await;
        proxy.take_over("orders-2");
        elapse(Duration::ZERO).await;
        proxy.turn_away();
        elapse(secs(3)).await;
        next.accept_paths();
        elapse(secs(11)).await;
        next.assert_registered(&[], reclaims);
        proxy.welcome();
        next.end(REQUESTS, Ok(()));
        elapse(Duration::ZERO).await;
        proxy.assert_registered(&[0], &[18]);
        agent.assert_connected_to(FIRST);
    }
}

// The first giving the path back doesn't make it the agent's at the second
#[tokio::test(start_paused = true)]
async fn a_path_lost_at_two_proxies_is_reclaimed_until_each_gives_it() {
    let (network, proxy, settings) = one_proxy();
    let next = FakeProxy::start(&network, SECOND);
    let _agent = network.run(settings.proxy(SECOND)).await;
    elapse(secs(4)).await;
    proxy.take_over("orders-2");
    elapse(Duration::ZERO).await;
    proxy.turn_away();
    elapse(secs(3)).await;
    next.take_over("orders-2");
    elapse(Duration::ZERO).await;
    proxy.accept_paths();
    proxy.welcome();
    next.end(REQUESTS, Ok(()));
    elapse(secs(4)).await;
    next.accept_paths();
    proxy.turn_away();
    elapse(secs(5)).await;
    next.assert_registered(&[], &[7, 16]);

    // It's the agent's again at both, so the next connection takes it as any path
    proxy.welcome();
    next.end(REQUESTS, Ok(()));
    elapse(secs(3)).await;
    proxy.assert_registered(&[0, 19], &[10]);
}

// A proxy refuses a reclaim so, as of a path lost at another proxy, and the connection can end before the agent reads the
// notice of who has the path
#[tokio::test(start_paused = true)]
async fn a_path_refused_as_another_agents_is_lost() {
    // Why the proxy refuses it at first, and when the agent registers it as any path, and reclaims it
    for (cause, taking, reclaiming) in [
        (PathRejectionCause::HeldByAnotherAgent, &[0][..], &[10, 15][..]),
        (PathRejectionCause::PathFull, &[0, 10], &[15]),
    ] {
        let (network, proxy, settings) = one_proxy();
        proxy.answer_paths(cause);
        let _agent = network.run(settings).await;
        elapse(secs(5)).await;
        proxy.answer_paths(PathRejectionCause::HeldByAnotherAgent);
        elapse(secs(10)).await;
        proxy.end(REQUESTS, Ok(()));
        elapse(Duration::ZERO).await;
        proxy.assert_registered(taking, reclaiming);
    }
}

// The proxy says only once that a path is free, so a call that fails then mustn't leave the path to a wait that has grown
// to 5 minutes
#[tokio::test(start_paused = true)]
async fn a_free_path_is_soon_asked_for_again() {
    let (_network, proxy, _agent) = one_agent().await;
    proxy.take_over("orders-2");
    elapse(secs(800)).await;
    proxy.fail_paths(Some(Status::internal("no")));
    proxy.leave();
    elapse(secs(1)).await;
    proxy.fail_paths(None);
    elapse(secs(800)).await;
    proxy.assert_registered(&[0], &[&RETRIES[..], &[800, 810]].concat());
}

// The proxy also tells an agent it refused a path once no agent serves the path. The agent never had it, so it doesn't say
// that another agent took it. Every agent waiting is told together, so it asks only for a path nobody else got first.
#[tokio::test(start_paused = true)]
async fn a_refused_path_is_registered_once_it_is_free() {
    let (network, proxy, settings) = one_proxy();
    proxy.answer_paths(PathRejectionCause::HeldByAnotherIdentity);
    let agent = network.run(settings).await;
    elapse(secs(800)).await;
    proxy.leave();
    elapse(secs(800)).await;
    proxy.assert_registered(&[&[0], &RETRIES[..]].concat(), &[800]);
    assert_eq!(agent.log.count("Another agent took"), 0, "{}", agent.log.text());
}

// The proxy keeps only the last notice of a path that the agent hasn't read, so an agent that took a path and left can be
// news only by its leaving
#[tokio::test(start_paused = true)]
async fn a_path_lost_and_freed_at_once_is_taken_back() {
    let (_network, proxy, _agent) = one_agent().await;
    elapse(secs(4)).await;
    proxy.leave();
    elapse(secs(800)).await;
    proxy.assert_registered(&[0], &[4]);
}

// The proxy's answer and its notices come on different streams, so a path can be lost again before the agent has read
// that it got it back
#[tokio::test(start_paused = true)]
async fn a_path_lost_before_its_registration_is_answered_is_still_lost() {
    let (_network, proxy, _agent) = one_agent().await;
    elapse(secs(4)).await;
    proxy.hold_answers_to_paths(true);
    proxy.leave();
    elapse(secs(1)).await;
    proxy.notify(held("orders-3"));
    elapse(secs(1)).await;
    proxy.hold_answers_to_paths(false);
    elapse(secs(800)).await;
    proxy.assert_registered(&[0], &[4, 16]);
}

// And freed again, which the proxy doesn't say twice
#[tokio::test(start_paused = true)]
async fn a_path_freed_before_its_registration_is_answered_is_asked_for_at_once() {
    let (_network, proxy, _agent) = one_agent().await;
    proxy.take_over("orders-2");
    elapse(secs(9)).await;
    proxy.answer_paths(PathRejectionCause::HeldByAnotherAgent);
    proxy.hold_answers_to_paths(true);
    elapse(secs(2)).await;
    proxy.notify(free());
    elapse(secs(1)).await;
    proxy.hold_answers_to_paths(false);
    elapse(secs(5)).await;
    // The first answer is of before it was free
    proxy.assert_registered(&[0], &[10, 12]);
}

#[tokio::test(start_paused = true)]
async fn a_proxy_with_no_path_notices_keeps_its_agent() {
    let (network, proxy, settings) = one_proxy();
    proxy.state().no_notices = true;
    proxy.state().keepalive_millis = 30_000;
    let _agent = network.run(settings).await;
    for _ in 0..27 {
        elapse(secs(30)).await;
        proxy.scrape(ScrapeRequest { keepalive: true, ..Default::default() });
    }
    assert_eq!((proxy.times_of("registerAgent").len(), proxy.times_of(NOTICES).len()), (1, 1));
}

// As nginx answers a call it has no location for, which says it in HTTP's words, not gRPC's
#[tokio::test(start_paused = true)]
async fn a_gateway_with_no_path_notices_keeps_its_agent() {
    let (network, proxy, settings) = one_proxy();
    proxy.state().gateway = Box::new(|call| (call == NOTICES).then(|| page(404)));
    let agent = network.run(settings).await;
    elapse(secs(60)).await;
    assert_eq!(proxy.times_of("registerAgent").len(), 1, "{}", agent.log.text());
    agent.assert_connected_to(FIRST);
}

// A gateway that doesn't know the call can say so once it has opened the stream
#[tokio::test(start_paused = true)]
async fn an_agent_told_late_that_there_are_no_path_notices_goes_on() {
    let (_network, proxy, agent) = one_agent().await;
    proxy.end(NOTICES, Err(Status::unimplemented("no such call")));
    elapse(secs(800)).await;
    assert_eq!((proxy.times_of("registerAgent").len(), proxy.times_of(NOTICES).len()), (1, 1), "{}", agent.log.text());
}

// The call for it is the one that finds out that the connection takes no more
#[tokio::test(start_paused = true)]
async fn a_path_that_is_free_as_the_connection_is_retired_is_taken_back_at_once() {
    for filter_off in [false, true] {
        let network = Network::new();
        let proxy = FakeProxy::start_as(&network, FIRST, |server| server.max_connection_age(secs(22)));
        proxy.state().filter_off = filter_off;
        let _agent = network.run(serving_metrics().proxy(FIRST)).await;
        elapse(secs(16)).await;
        proxy.take_over("orders-2");
        // After the heartbeat at 20 seconds
        elapse(secs(7)).await;
        proxy.leave();
        elapse(secs(10)).await;
        proxy.assert_registered(&[0], &[23]);
    }
}

// A notice with no path is the stream's keepalive
#[tokio::test(start_paused = true)]
async fn a_notice_of_no_path_of_the_agents_is_ignored() {
    let (_network, proxy, agent) = one_agent().await;
    let said = agent.log.text();
    proxy.notify(PathNotice::default());
    proxy.notify(PathNotice { path: "other".to_owned(), ..held("orders-2") });
    elapse(secs(800)).await;
    proxy.assert_registered(&[0], &[]);
    assert_eq!(agent.log.text(), said);
}

/// Has the agent lose "metrics", and be refused it for good once it's free.
async fn lose_for_good(proxy: &FakeProxy) {
    proxy.take_over("orders-2");
    elapse(secs(1)).await;
    proxy.answer_paths(PathRejectionCause::NotAuthorized);
    proxy.notify(free());
    elapse(secs(1)).await;
}

#[tokio::test(start_paused = true)]
async fn a_lost_path_refused_for_good_is_not_asked_for_again_on_the_connection() {
    let (_network, proxy, _agent) = agent_with(|settings| settings.path(Path::new("other", up))).await;
    lose_for_good(&proxy).await;
    proxy.notify(free());
    elapse(secs(800)).await;
    proxy.assert_registered(&[0, 0], &[1]);
    assert_eq!(proxy.times_of("registerAgent").len(), 1);
}

#[tokio::test(start_paused = true)]
async fn an_agent_whose_last_path_is_refused_for_good_tries_its_next_proxy() {
    let (network, proxy, agent) = agent_with(|settings| settings.proxy(SECOND)).await;
    let next = FakeProxy::start(&network, SECOND);
    lose_for_good(&proxy).await;
    elapse(secs(3)).await;
    agent.assert_connected_to(SECOND);
    // An agent may serve the path there too
    next.assert_registered(&[], &[3]);
}

// A call that fails says nothing of who has the path
#[tokio::test(start_paused = true)]
async fn a_reclaim_that_fails_is_tried_again() {
    let (_network, proxy, _agent) = one_agent().await;
    proxy.fail_paths(Some(Status::internal("no")));
    proxy.leave();
    elapse(secs(5)).await;
    proxy.fail_paths(None);
    elapse(secs(800)).await;
    assert_eq!(proxy.times_of("registerAgent").len(), 1);
    proxy.assert_registered(&[0], &[0, 10]);
}

// The proxy refuses every call of an agent it no longer knows, as when it drops the agent before the agent reads that its
// streams have ended. That's the connection's end, and no word on the path
#[tokio::test(start_paused = true)]
async fn a_proxy_that_no_longer_knows_the_agent_has_not_refused_its_path() {
    let (network, proxy, agent) = agent_with(|settings| settings.proxy(SECOND)).await;
    let next = FakeProxy::start(&network, SECOND);
    elapse(secs(4)).await;
    let mut is_known = false;
    proxy.state().path_cause = Box::new(move |_| {
        let cause =
            if is_known { PathRejectionCause::RejectionCauseUnspecified } else { PathRejectionCause::InvalidAgent };
        is_known = true;
        cause
    });
    proxy.notify(free());
    elapse(Duration::ZERO).await;
    agent.assert_connected_to(FIRST);
    assert_eq!(next.times_of("connectAgent").len(), 0);
    assert_eq!(agent.log.count("refused a path"), 0, "{}", agent.log.text());
    // It's still lost, so the next connection doesn't take it from an agent that got it meanwhile
    proxy.assert_registered(&[0], &[4, 4]);
}

// An agent can lose every path at once, as in a deploy, and the proxy takes only so many of its calls at a time
#[tokio::test(start_paused = true)]
async fn paths_due_together_are_asked_for_a_few_at_a_time() {
    const PATHS: usize = 50;
    let (network, proxy, settings) = one_proxy();
    proxy.answer_paths(PathRejectionCause::HeldByAnotherAgent);
    let _agent = network.run(with_paths(settings, PATHS)).await;
    assert_eq!(proxy.paths().len(), PATHS);
    proxy.hold_answers_to_paths(true);
    elapse(secs(10)).await;
    assert_eq!(proxy.paths().len(), PATHS + MAX_ASKED_AT_ONCE);
    proxy.hold_answers_to_paths(false);
    elapse(Duration::ZERO).await;
    assert_eq!(proxy.paths().len(), 2 * PATHS);
}

// Over a slow link, an agent with thousands of paths took minutes to connect when it asked for one after another
#[tokio::test(start_paused = true)]
async fn an_agent_asks_for_several_paths_at_once_as_it_connects() {
    const PATHS: usize = 50;
    for failure in [None, Some(Status::internal("no"))] {
        let (network, proxy, settings) = one_proxy();
        proxy.hold_answers_to_paths(true);
        proxy.fail_paths(failure.clone());
        let agent = network.run(with_paths(settings, PATHS)).await;
        assert_eq!((proxy.paths().len(), agent.status.is_connected()), (MAX_ASKED_AT_ONCE, false));
        proxy.hold_answers_to_paths(false);
        elapse(Duration::ZERO).await;
        // The first failure ends the attempt, and is what the log gives as the reason
        let (asked, warnings) = if failure.is_none() { (PATHS, 0) } else { (MAX_ASKED_AT_ONCE, 1) };
        assert_eq!((proxy.paths().len(), agent.status.is_connected()), (asked, failure.is_none()));
        let log = &agent.log;
        assert_eq!((log.count("WARN"), log.count(r#"during="registerPath""#)), (warnings, warnings), "{}", log.text());
    }
}

// One the proxy never answers ends only at its deadline, and the agent would connect again only then
#[tokio::test(start_paused = true)]
async fn a_path_that_fails_as_the_agent_connects_ends_the_others() {
    let (network, proxy, settings) = one_proxy();
    proxy.hold_answers_to_paths(true);
    proxy.state().failing_path = Some("p1");
    let _agent = network.run(with_paths(settings, 3)).await;
    elapse(secs(3)).await;
    assert_eq!(proxy.times_of("registerAgent"), at(&[0, 3]));
}

#[tokio::test(start_paused = true)]
async fn another_agents_name_cannot_flood_the_log() {
    let (_network, proxy, agent) = one_agent().await;
    proxy.take_over(&"x".repeat(100_000));
    elapse(secs(1)).await;
    let log = agent.log.text();
    assert!(log.contains("by=\"xxx") && log.len() < 5000, "got {} bytes: {log:.300}", log.len());
}

/// The causes docs/AGENT_PROTOCOL.md says to retry, to which AgentProtocolDocTest holds `is_retryable`.
const RETRYABLE: [PathRejectionCause; 5] = [
    PathRejectionCause::HeldByAnotherIdentity,
    PathRejectionCause::ConsolidationMismatch,
    PathRejectionCause::HeldByAnotherAgent,
    PathRejectionCause::PathFull,
    PathRejectionCause::PathBudgetFull,
];

#[test]
fn only_a_cause_that_can_clear_is_retryable() {
    let known = (0..).map_while(|number| PathRejectionCause::try_from(number).ok());
    assert_eq!(known.filter(|cause| is_retryable(*cause as i32)).collect::<Vec<_>>(), RETRYABLE);
    // One of a later proxy's
    assert!(!is_retryable(99));
}

#[tokio::test(start_paused = true)]
async fn a_refused_path_is_retried_only_for_a_cause_that_can_clear() {
    for (cause, times) in [
        (PathRejectionCause::PathFull, [&[0, 0], &RETRIES[..]].concat()),
        (PathRejectionCause::NotAuthorized, vec![0, 0]),
    ] {
        let (network, proxy, settings) = one_proxy();
        proxy.state().path_cause = Box::new(move |path| match path {
            "refused" => cause,
            _ => PathRejectionCause::RejectionCauseUnspecified,
        });
        let _agent = network.run(settings.path(Path::new("refused", up))).await;
        elapse(secs(800)).await;
        proxy.assert_registered(&times, &[]);
        assert_eq!(proxy.times_of("registerAgent").len(), 1);
    }
}

// A call that fails says nothing of the path. It ends an attempt to connect, but not a connection that works
#[tokio::test(start_paused = true)]
async fn a_retry_that_fails_is_tried_again() {
    let (network, proxy, settings) = one_proxy();
    proxy.answer_paths(PathRejectionCause::PathFull);
    let _agent = network.run(settings).await;
    proxy.fail_paths(Some(Status::internal("no")));
    elapse(secs(15)).await;
    proxy.fail_paths(None);
    proxy.accept_paths();
    elapse(secs(3600)).await;
    assert_eq!(proxy.times_of("registerAgent").len(), 1);
    proxy.assert_registered(&[0, 10, 20], &[]);
}

#[tokio::test(start_paused = true)]
async fn an_agent_left_with_nothing_to_serve_tries_its_next_proxy() {
    for retried in [false, true] {
        let (network, proxy, settings) = one_proxy();
        let _next = FakeProxy::start(&network, SECOND);
        let mut first = retried;
        proxy.state().path_cause = Box::new(move |_| {
            let cause = if first { PathRejectionCause::PathFull } else { PathRejectionCause::NotAuthorized };
            first = false;
            cause
        });
        let agent = network.run(settings.proxy(SECOND)).await;
        // The retry is at 10 seconds, and a second attempt at the first proxy would put off the next one's
        elapse(secs(10)).await;
        agent.assert_connected_to(SECOND);
        // The log doesn't say the agent connected to a proxy that refused every path
        let connected = format!("The agent is connected proxy=\"{FIRST}\"");
        assert_eq!(agent.log.count(&connected), usize::from(retried), "{}", agent.log.text());
    }
}
