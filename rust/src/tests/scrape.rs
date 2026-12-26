use std::{
    panic::panic_any,
    sync::{
        Arc, Mutex,
        atomic::{AtomicUsize, Ordering::SeqCst},
        mpsc,
    },
    thread,
    time::Duration,
};

use tokio::{
    runtime::Handle,
    time::{Instant, sleep},
};

use super::{Agent, Metrics, Path, Scrape, SourceError, log::Log};
use crate::{
    pb::{ScrapeRequest, ScrapeResponse},
    scrape::{MAX_BODY_SIZE, SOURCE_STOP_TIME, text_only_accept},
    tests::result::body_of,
};

const PROTOBUF: &str =
    "application/vnd.google.protobuf;proto=io.prometheus.client.MetricFamily;encoding=delimited;q=0.6";
const OPEN_METRICS: &str = "application/openmetrics-text;version=1.0.0;escaping=allow-utf-8;q=0.5";
const TEXT: &str = "text/plain;version=0.0.4;q=0.3";

/// An agent that serves `source` at the path "metrics", and stops a scrape after `timeout`.
fn serving(
    timeout: Duration,
    source: impl Fn(&Scrape) -> Result<Metrics, SourceError> + Send + Sync + 'static,
) -> Agent {
    Agent::builder().proxy("localhost").path(Path::new("metrics", source)).scrape_timeout(timeout).build().unwrap()
}

/// Time enough for any source that doesn't mean to be slow.
const AMPLE: Duration = Duration::from_secs(60);
const BRIEF: Duration = Duration::from_millis(50);

pub(super) fn scrape_of(path: &str) -> ScrapeRequest {
    ScrapeRequest { path: path.to_owned(), scrape_id: 1, ..Default::default() }
}

pub(super) async fn answer(agent: &Agent, request: &ScrapeRequest) -> ScrapeResponse {
    agent.scrape(request, Instant::now()).await.into_response("7", 1)
}

async fn answer_metrics(agent: &Agent) -> ScrapeResponse {
    answer(agent, &scrape_of("metrics")).await
}

#[test]
fn a_text_scrape_is_asked_only_for_text() {
    for (given, want) in [
        ("".to_owned(), "".to_owned()),
        (PROTOBUF.to_owned(), "".to_owned()),
        (format!("{PROTOBUF},{OPEN_METRICS},{TEXT}"), format!("{OPEN_METRICS},{TEXT}")),
        (format!("{PROTOBUF}, {TEXT}, */*;q=0.1"), format!("{TEXT},*/*;q=0.1")),
        ("TEXT/PLAIN".to_owned(), "TEXT/PLAIN".to_owned()),
        (format!("application/*,{TEXT}"), TEXT.to_owned()),
        // Some libraries look for the type anywhere in the header
        ("text/plain;x=application/vnd.google.Protobuf".to_owned(), "".to_owned()),
        ("application/json, text/html".to_owned(), "".to_owned()),
    ] {
        assert_eq!(text_only_accept(&given), want, "{given:?}");
    }
}

/// What a source is told of `request`, as `see` gives it.
async fn seen<T: Send + 'static>(request: ScrapeRequest, see: impl Fn(&Scrape) -> T + Send + Sync + 'static) -> T {
    let (tell, told) = mpsc::channel();
    let agent = serving(AMPLE, move |scrape| {
        let _ = tell.send(see(scrape));
        Ok(Metrics::text(""))
    });
    answer(&agent, &request).await;
    told.try_recv().expect("the source wasn't called")
}

#[tokio::test]
async fn a_source_sees_the_scrape() {
    for (protobuf, want_accept) in [(true, format!("{PROTOBUF},{TEXT}")), (false, TEXT.to_owned())] {
        let request = ScrapeRequest {
            encoded_query_params: "name%5B%5D=up&name%5B%5D=a%26b&other=1".to_owned(),
            accept: format!("{PROTOBUF},{TEXT}"),
            auth_header: "Basic secret".to_owned(),
            scrape_timeout_millis: 2500,
            protobuf,
            ..scrape_of("metrics")
        };
        let see = |scrape: &Scrape| {
            assert!(!format!("{scrape:?}").contains("secret"));
            let strings = [scrape.accept(), scrape.query(), scrape.authorization().unwrap()].map(str::to_owned);
            (strings, scrape.names(), scrape.timeout(), scrape.wants_protobuf(), scrape.is_over())
        };
        let (strings, names, timeout, wants_protobuf, is_over) = seen(request, see).await;
        assert_eq!(strings, [&want_accept, "name%5B%5D=up&name%5B%5D=a%26b&other=1", "Basic secret"]);
        assert_eq!(names, ["up", "a&b"]);
        assert_eq!((wants_protobuf, is_over), (protobuf, false));
        assert!(timeout <= Duration::from_millis(2500) && timeout > Duration::from_millis(1500), "{timeout:?}");
    }
    let nothing = seen(scrape_of("metrics"), |scrape| {
        (scrape.accept().to_owned(), scrape.names(), scrape.authorization().map(str::to_owned))
    });
    assert_eq!(nothing.await, (String::new(), vec![], None));
}

// As Prometheus asks for it: it prefers protobuf only when it's to scrape native histograms
#[tokio::test]
async fn protobuf_is_wanted_when_it_is_preferred() {
    for (accept, want) in [
        (format!("{PROTOBUF},{OPEN_METRICS},{TEXT}"), true),
        (format!("{OPEN_METRICS},{TEXT},{PROTOBUF}"), true),
        (PROTOBUF.replace(";q=0.6", ""), true),
        (PROTOBUF.replace("0.6", "0.4") + "," + OPEN_METRICS, false),
        (PROTOBUF.replace("0.6", "0"), false),
        // Encodings no library here writes, and a message that isn't Prometheus's
        (PROTOBUF.replace("delimited", "text"), false),
        (PROTOBUF.replace("MetricFamily", "Other"), false),
        (format!("{TEXT},*/*"), false),
        (String::new(), false),
    ] {
        let request = ScrapeRequest { accept: accept.clone(), protobuf: true, ..scrape_of("metrics") };
        assert_eq!(seen(request, Scrape::wants_protobuf).await, want, "{accept}");
    }
}

#[tokio::test]
async fn a_scrape_answers_with_what_its_source_gives() {
    let default = "text/plain; version=0.0.4; charset=utf-8";
    for (given, content_type) in [("text/x; a=b", "text/x; a=b"), (" ", default)] {
        let agent = serving(AMPLE, move |_| Ok(Metrics::new(given, "up 1\n")));
        let answer = answer_metrics(&agent).await;
        assert_eq!((answer.status_code, answer.content_type.as_str()), (200, content_type));
        assert_eq!(body_of(&answer), b"up 1\n");
    }
}

#[tokio::test]
async fn a_path_the_agent_does_not_serve_is_not_found() {
    let agent = serving(AMPLE, |_| Ok(Metrics::text("")));
    assert_eq!(answer(&agent, &scrape_of("other")).await.status_code, 404);
}

#[tokio::test]
async fn only_a_debug_scrape_has_a_url() {
    let agent = serving(AMPLE, |_| Ok(Metrics::text("")));
    for (debug_enabled, url) in [(false, ""), (true, "in-process")] {
        let request = ScrapeRequest { debug_enabled, ..scrape_of("metrics") };
        assert_eq!(answer(&agent, &request).await.url, url);
    }
}

// The proxy shows the reason on its dashboard, and a source's own words can hold what isn't its to know
#[tokio::test]
async fn a_source_that_ends_badly_fails_only_its_scrape() {
    type Ending = fn() -> Result<Metrics, SourceError>;
    let endings: [(&str, Ending); 4] = [
        ("an error", || Err("password is hunter2".into())),
        ("a panic", || panic!("password is hunter2")),
        ("a panic that formats", || panic!("password is {}", "hunter2")),
        ("a panic with no message", || panic_any(7)),
    ];
    for (name, end) in endings {
        let calls = AtomicUsize::new(0);
        let agent =
            serving(AMPLE, move |_| if calls.fetch_add(1, SeqCst) == 0 { end() } else { Ok(Metrics::text("")) });
        let log = Log::capture();
        let failed = answer_metrics(&agent).await;
        assert_eq!((failed.status_code, failed.valid_response), (503, false), "{name}");
        assert!(!failed.failure_reason.is_empty() && !failed.failure_reason.contains("hunter2"), "{name}: {failed:?}");
        assert_eq!(log.text().contains("hunter2"), name != "a panic with no message", "{name}: {}", log.text());
        assert_eq!(answer_metrics(&agent).await.status_code, 200, "{name}");
    }
}

#[tokio::test]
async fn a_body_over_the_limit_is_refused() {
    for (size, status) in [(MAX_BODY_SIZE, 200), (MAX_BODY_SIZE + 1, 413)] {
        let agent = serving(AMPLE, move |_| Ok(Metrics::new("text/plain", vec![b'x'; size])));
        assert_eq!(answer_metrics(&agent).await.status_code, status);
    }
}

#[tokio::test(start_paused = true)]
async fn a_scrape_stops_at_the_shorter_timeout() {
    for (millis, want) in [(2500, 2500), (60_000, 15_000), (0, 15_000), (-1, 15_000), (i64::MAX, 15_000)] {
        let agent = serving(Duration::from_secs(15), |scrape| {
            while !scrape.is_over() {
                thread::sleep(Duration::from_millis(1));
            }
            Ok(Metrics::text("partial 1\n"))
        });
        let started = Instant::now();
        let request = ScrapeRequest { scrape_timeout_millis: millis, ..scrape_of("metrics") };
        let answer = answer(&agent, &request).await;
        assert_eq!((answer.status_code, body_of(&answer).as_slice()), (408, &b""[..]), "{millis}");
        let took = started.elapsed();
        let want = Duration::from_millis(want);
        assert!(took >= want && took <= want + SOURCE_STOP_TIME, "{millis}: took {took:?}, want {want:?}");
    }
}

#[tokio::test]
async fn a_timeout_no_clock_can_hold_is_as_long_as_any() {
    let agent = serving(Duration::MAX, |_| Ok(Metrics::text("")));
    assert_eq!(answer_metrics(&agent).await.status_code, 200);
}

#[tokio::test(start_paused = true)]
async fn a_scrape_that_waited_out_its_timeout_is_not_run() {
    let calls = Arc::new(AtomicUsize::new(0));
    let counted = calls.clone();
    let agent = serving(BRIEF, move |_| {
        counted.fetch_add(1, SeqCst);
        Ok(Metrics::text(""))
    });
    let arrived = Instant::now();
    sleep(BRIEF).await;
    let answer = agent.scrape(&scrape_of("metrics"), arrived).await.into_response("7", 1);
    assert_eq!((answer.status_code, calls.load(SeqCst)), (408, 0));
}

// A scrape that times out lets the next one waiting start, which may be of the same path
#[tokio::test]
async fn a_source_that_stops_with_its_scrape_leaves_its_path_served() {
    let calls = AtomicUsize::new(0);
    let agent = serving(BRIEF, move |scrape| {
        while calls.load(SeqCst) == 0 && !scrape.is_over() {
            thread::sleep(Duration::from_millis(1));
        }
        calls.fetch_add(1, SeqCst);
        Ok(Metrics::text(""))
    });
    assert_eq!(answer_metrics(&agent).await.status_code, 408);
    assert_eq!(answer_metrics(&agent).await.status_code, 200);
}

/// A source whose first calls each wait for a word that lets them return, and how many it has had.
struct Hung {
    agent: Agent,
    calls: Arc<AtomicUsize>,
    release: Vec<mpsc::Sender<()>>,
}

fn hung(calls_to_hang: usize) -> Hung {
    let (release, words): (Vec<_>, Vec<_>) = (0..calls_to_hang).map(|_| mpsc::channel::<()>()).unzip();
    let words = Mutex::new(words);
    let calls = Arc::new(AtomicUsize::new(0));
    let counted = calls.clone();
    let agent = serving(BRIEF, move |_| {
        counted.fetch_add(1, SeqCst);
        let word = words.lock().unwrap().pop();
        if let Some(word) = word {
            let _ = word.recv();
        }
        Ok(Metrics::text(""))
    });
    Hung { agent, calls, release }
}

impl Hung {
    async fn served_again(&self) {
        while answer_metrics(&self.agent).await.status_code != 200 {
            sleep(Duration::from_millis(1)).await;
        }
    }
}

#[tokio::test]
async fn a_path_is_not_called_until_every_call_left_behind_returns() {
    let mut hung = hung(2);
    let started = Instant::now();
    let (one, two) = tokio::join!(answer_metrics(&hung.agent), answer_metrics(&hung.agent));
    assert_eq!((one.status_code, two.status_code), (408, 408));
    let took = started.elapsed();
    assert!(took >= BRIEF + SOURCE_STOP_TIME && took < Duration::from_secs(5), "took {took:?}");

    for left in [2, 1] {
        let refused = answer_metrics(&hung.agent).await;
        assert_eq!((refused.status_code, hung.calls.load(SeqCst)), (503, 2), "with {left} left");
        drop(hung.release.pop());
        thread::sleep(BRIEF);
    }
    hung.served_again().await;
}

// As when the connection ends, and its scrapes with it
#[tokio::test]
async fn a_scrape_that_is_dropped_leaves_its_source_behind_too() {
    let mut hung = hung(1);
    tokio::select! {
        biased;
        _ = answer_metrics(&hung.agent) => panic!("the scrape ended"),
        () = sleep(BRIEF / 2) => {}
    }
    let started = Instant::now();
    assert_eq!(answer_metrics(&hung.agent).await.status_code, 503);
    assert!(started.elapsed() < BRIEF && hung.calls.load(SeqCst) == 1);
    hung.release.clear();
    hung.served_again().await;
}

#[tokio::test]
async fn a_source_is_told_when_its_scrape_is_dropped() {
    let (told, mut stopped) = tokio::sync::mpsc::unbounded_channel();
    let agent = serving(AMPLE, move |scrape| {
        while !scrape.is_over() {
            thread::sleep(Duration::from_millis(1));
        }
        let _ = told.send(());
        Ok(Metrics::text(""))
    });
    tokio::select! {
        biased;
        _ = answer_metrics(&agent) => panic!("the scrape ended"),
        () = sleep(BRIEF) => {}
    }
    tokio::time::timeout(AMPLE, stopped.recv()).await.unwrap();
}

// The call before has to be over by the time its answer is out
#[tokio::test]
async fn scrapes_right_after_each_other_are_all_answered() {
    let agent = serving(AMPLE, |_| Ok(Metrics::text("up 1\n")));
    for n in 0..5000 {
        assert_eq!(answer_metrics(&agent).await.status_code, 200, "scrape {n}");
    }
}

#[tokio::test]
async fn a_source_can_use_the_programs_runtime() {
    let agent = serving(AMPLE, |_| {
        let (tell, told) = tokio::sync::oneshot::channel();
        tokio::spawn(async move { tell.send("up 1\n") });
        Ok(Metrics::text(Handle::current().block_on(told)?))
    });
    let answer = answer_metrics(&agent).await;
    assert_eq!((answer.status_code, body_of(&answer).as_slice()), (200, &b"up 1\n"[..]), "{}", answer.failure_reason);
}

// The time a scrape waits behind others counts too, so a source told of the whole would run past the end
#[tokio::test]
async fn a_source_is_told_how_much_time_is_left() {
    let (tell, told) = mpsc::channel();
    let agent = serving(AMPLE, move |scrape| {
        let first = scrape.timeout();
        thread::sleep(Duration::from_millis(5));
        let _ = tell.send((first, scrape.timeout()));
        Ok(Metrics::text(""))
    });
    let waited = AMPLE / 2;
    agent.scrape(&scrape_of("metrics"), Instant::now() - waited).await;
    let (first, second) = told.recv().unwrap();
    assert!(first <= AMPLE - waited && second < first, "{first:?}, then {second:?}");
}
