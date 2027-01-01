//! A proxy that keeps what an agent sends it, and fails as a test asks, which a real one can't be made to. It holds an
//! agent only to what the test looks for: the conformance suite runs the agent against the real one.
//!
//! The tests run on tokio's paused clock, which moves on, to the next thing due, only once every task waits. So the agent
//! keeps its real timings, a test can say when something happens, and once a test has let a millisecond pass, everything
//! due by then has happened. The clock would move past a source's thread, which it knows nothing of, so a test that has
//! sources called waits with [`until`], during which no time passes.

use std::{
    collections::{HashMap, HashSet},
    error, fmt,
    future::{pending, ready},
    io,
    sync::{
        Arc, Mutex, MutexGuard,
        atomic::{AtomicUsize, Ordering::SeqCst},
    },
    thread,
    time::{self, Duration},
};

use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWriteExt, DuplexStream, copy_bidirectional, duplex, split},
    sync::{mpsc, oneshot, watch},
    task::{JoinHandle, yield_now},
    time::{Instant, sleep},
};
use tokio_rustls::{TlsAcceptor, rustls::ServerConfig};
use tokio_stream::wrappers::UnboundedReceiverStream;
use tonic::{
    Code, Request, Response, Status, Streaming, body::Body, codegen::http, service::Routes, transport::Server,
};
use tower::{Service, layer::layer_fn, service_fn};

use super::{Agent, Metrics, Path, Scrape, SourceError, log::Log};
use crate::{
    Builder,
    dial::{Address, BoxError, Dial, Dialing, Io, Untried},
    pb::{
        proxy_service_server::{ProxyService, ProxyServiceServer},
        *,
    },
};

pub(super) const FIRST: &str = "10.0.0.1:50051";
pub(super) const SECOND: &str = "10.0.0.2:50051";
pub(super) const THIRD: &str = "10.0.0.3:50051";

pub(super) fn secs(secs: u64) -> Duration {
    Duration::from_secs(secs)
}

/// Lets `time` pass, and then everything due by the end of it happen.
pub(super) async fn elapse(time: Duration) {
    sleep(time + Duration::from_millis(1)).await;
}

/// Waits for `condition`, for sources' threads as long as it takes, while the tests' clock stands still.
pub(super) async fn until(mut condition: impl FnMut() -> bool) {
    let started = time::Instant::now();
    while !condition() {
        assert!(started.elapsed() < secs(20), "it never came");
        thread::sleep(Duration::from_micros(100));
        yield_now().await;
    }
}

/// A network in memory, on which only the proxies a test starts are listening.
#[derive(Clone)]
pub(super) struct Network(Arc<NetworkState>);

struct NetworkState {
    started: Instant,
    listeners: Mutex<HashMap<String, mpsc::UnboundedSender<io::Result<DuplexStream>>>>,
    dials: AtomicUsize,
}

impl Network {
    pub(super) fn new() -> Self {
        Self(Arc::new(NetworkState {
            started: Instant::now(),
            listeners: Mutex::default(),
            dials: AtomicUsize::new(0),
        }))
    }

    /// How many times an agent has dialed.
    pub(super) fn dials(&self) -> usize {
        self.0.dials.load(SeqCst)
    }

    /// The time since the test began, in tenths of a second, which leaves out what [`elapse`] adds.
    fn now(&self) -> Duration {
        Duration::from_millis(self.0.started.elapsed().as_millis() as u64 / 100 * 100)
    }

    /// Runs an agent with these settings, and has it connect.
    pub(super) async fn run(&self, settings: Builder) -> Running {
        self.run_logging(settings, Log::capture()).await
    }

    pub(super) async fn run_logging(&self, settings: Builder, log: Log) -> Running {
        run_agent(settings.build().unwrap().dialing(self.clone()), log).await
    }
}

pub(super) async fn run_agent(agent: Agent, log: Log) -> Running {
    let status = agent.status();
    let (stop, stopped) = oneshot::channel::<()>();
    let task = tokio::spawn(agent.run(stopped));
    elapse(Duration::ZERO).await;
    Running { status, log, stop, task }
}

/// A test's stand-in for the network, which gives the agent whatever connection it likes.
impl<F: Fn(&Address) -> Dialing + Send + Sync> Dial for F {
    fn dial(&self, to: &Address, _: &Untried) -> Dialing {
        self(to)
    }
}

/// A dial that has its connection at once.
pub(super) fn connected(connection: DuplexStream) -> Dialing {
    Box::pin(ready(Ok(Box::new(connection) as Box<dyn Io>)))
}

/// Runs an agent of the proxy at [`FIRST`] that dials it with `dial`.
pub(super) async fn run_dialing(dial: impl Fn(&Address) -> Dialing + Send + Sync + 'static) -> Running {
    run_agent(serving_metrics().proxy(FIRST).build().unwrap().dialing(dial), Log::capture()).await
}

impl Dial for Network {
    fn dial(&self, to: &Address, _: &Untried) -> Dialing {
        self.0.dials.fetch_add(1, SeqCst);
        let listener = self.0.listeners.lock().unwrap().get(&to.to_string()).cloned();
        Box::pin(async move {
            let listener = listener.ok_or_else(|| io::Error::from(io::ErrorKind::ConnectionRefused))?;
            let (ours, theirs) = duplex(64 * 1024);
            listener.send(Ok(theirs))?;
            Ok(Box::new(ours) as Box<dyn Io>)
        })
    }
}

/// Carries a connection as nginx does one that has a limit on its requests: as it takes the last of them, it tells the
/// agent so, with a GOAWAY, and ignores any the agent has sent by the time it hears. Those it took go on.
///
/// One that `reads_little` of a call ahead refuses each call that comes before the agent has acknowledged its settings.
pub(super) async fn nginx(
    agent: DuplexStream,
    proxy: Box<dyn Io>,
    requests: usize,
    reads_little: bool,
) -> io::Result<()> {
    let ((mut from_agent, to_agent), (mut from_proxy, mut to_proxy)) = (split(agent), split(proxy));
    // A frame at a time, as both directions write to it
    let to_agent = tokio::sync::Mutex::new(to_agent);
    let settings_sent = tokio::sync::Notify::new();
    let from_agent = async {
        let mut preface = [0; 24];
        from_agent.read_exact(&mut preface).await?;
        to_proxy.write_all(&preface).await?;
        let (mut taken, mut last, mut acknowledged, mut refused) = (0, 0, false, HashSet::new());
        loop {
            let (kind, stream, frame) = read_frame(&mut from_agent).await?;
            acknowledged |= kind == SETTINGS && frame[4] & 1 == 1;
            let is_new = kind == HEADERS && stream > last && taken < requests;
            if is_new && reads_little && !acknowledged {
                // Which nginx doesn't count, and does once its settings are on their way
                (last, _) = (stream, refused.insert(stream));
                settings_sent.notified().await;
                settings_sent.notify_one();
                let [a, b, c, d] = stream.to_be_bytes();
                to_agent.lock().await.write_all(&[0, 0, 4, 3, 0, a, b, c, d, 0, 0, 0, 7]).await?;
            } else if is_new {
                (taken, last) = (taken + 1, stream);
                if taken == requests {
                    let [a, b, c, d] = stream.to_be_bytes();
                    let go_away = [0, 0, 8, 7, 0, 0, 0, 0, 0, a, b, c, d, 0, 0, 0, 0];
                    to_agent.lock().await.write_all(&go_away).await?;
                }
            }
            if stream <= last && !refused.contains(&stream) {
                to_proxy.write_all(&frame).await?;
            }
        }
    };
    let from_proxy = async {
        loop {
            let (kind, _, mut frame) = read_frame(&mut from_proxy).await?;
            if reads_little && kind == SETTINGS && frame[4] & 1 == 0 {
                // Has the agent keep no table of headers, as the proxy never sees those of a call refused here
                frame[2] += 6;
                frame.extend([0, 1, 0, 0, 0, 0]);
            }
            to_agent.lock().await.write_all(&frame).await?;
            if kind == SETTINGS {
                settings_sent.notify_one();
            }
        }
    };
    tokio::select! {
        ended = from_agent => ended,
        ended = from_proxy => ended,
    }
}

/// Reads what the agent sends as far as its first call.
pub(super) async fn read_to_call(from: &mut (impl AsyncRead + Unpin)) {
    from.read_exact(&mut [0; 24]).await.unwrap();
    while read_frame(from).await.unwrap().0 != HEADERS {}
}

/// The type of the HTTP/2 frame that begins a call.
const HEADERS: u8 = 1;
const SETTINGS: u8 = 4;

/// The next HTTP/2 frame: its type, its stream, and all of it.
async fn read_frame(from: &mut (impl AsyncRead + Unpin)) -> io::Result<(u8, u32, Vec<u8>)> {
    let mut frame = vec![0; 9];
    from.read_exact(&mut frame).await?;
    let length = u32::from_be_bytes([0, frame[0], frame[1], frame[2]]);
    let (kind, stream) = (frame[3], u32::from_be_bytes([frame[5], frame[6], frame[7], frame[8]]));
    frame.resize(9 + length as usize, 0);
    from.read_exact(&mut frame[9..]).await?;
    Ok((kind, stream, frame))
}

/// What a gateway answers a call with itself.
type Answer = Result<http::Response<Body>, BoxError>;

/// An error page, as nginx answers a call it has no place for.
pub(super) fn page(status: u16) -> Answer {
    let page = http::Response::builder().status(status).header("content-type", "text/html");
    Ok(page.body(Body::new("<html>No</html>".to_owned())).unwrap())
}

/// A call's stream reset, which with `REFUSED_STREAM` says that nothing was done for it.
pub(super) fn reset(reason: h2::Reason) -> Answer {
    #[derive(Debug)]
    struct Reset(h2::Error);
    impl fmt::Display for Reset {
        fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.write_str("reset")
        }
    }
    // As its cause, or tonic's server makes a gRPC status of it
    impl error::Error for Reset {
        fn source(&self) -> Option<&(dyn error::Error + 'static)> {
            Some(&self.0)
        }
    }
    Err(Reset(reason.into()).into())
}

/// An agent under test.
pub(super) struct Running {
    pub(super) status: crate::Status,
    pub(super) log: Log,
    stop: oneshot::Sender<()>,
    task: JoinHandle<()>,
}

impl Running {
    /// Stops the agent, which has to end at once.
    pub(super) async fn stop(self) -> Log {
        let asked = Instant::now();
        self.stop.send(()).expect("the agent had ended");
        self.task.await.unwrap();
        assert_eq!(asked.elapsed(), Duration::ZERO, "the agent took its time to stop");
        assert!(!self.status.is_connected(), "the agent is stopped, and says it's connected");
        self.log
    }

    pub(super) fn assert_connected_to(&self, proxy: &str) {
        let got = (self.status.is_connected(), self.status.proxy_endpoint());
        assert_eq!(got, (true, proxy), "the log: {}", self.log.text());
    }
}

pub(super) fn up(_: &Scrape) -> Result<Metrics, SourceError> {
    Ok(Metrics::text("up 1\n"))
}

/// The settings of an agent that serves "up" at the path "metrics".
pub(super) fn serving_metrics() -> Builder {
    Agent::builder().name("orders").path(Path::new("metrics", up))
}

/// The settings of an agent that has this many paths in all, with the one `settings` give it.
pub(super) fn with_paths(settings: Builder, paths: usize) -> Builder {
    (1..paths).fold(settings, |settings, n| settings.path(Path::new(format!("p{n}"), up)))
}

/// A network with a proxy at [`FIRST`], and the settings of an agent that connects to it.
pub(super) fn one_proxy() -> (Network, FakeProxy, Builder) {
    let network = Network::new();
    let proxy = FakeProxy::start(&network, FIRST);
    (network, proxy, serving_metrics().proxy(FIRST))
}

/// These many seconds into a test, each.
pub(super) fn at(times: &[u64]) -> Vec<Duration> {
    times.iter().copied().map(secs).collect()
}

/// How a proxy answers a heartbeat.
#[derive(Clone, Copy)]
pub(super) enum Beat {
    Valid,
    Unknown,
    Fails,
    /// As over a connection that is gone with nothing to say so
    Unanswered,
}

type Causes = Box<dyn FnMut(&str) -> PathRejectionCause + Send>;
type Gateway = Box<dyn FnMut(&str) -> Option<Answer> + Send>;

/// A stream's end, as the proxy ends it: with an error, or as one that is done.
type End = Result<(), Status>;

/// How the proxy answers, which a test sets before the agent runs, or as it does, and what it has got.
pub(super) struct State {
    pub(super) agent_id: String,
    /// Whether its transport filter is off
    pub(super) filter_off: bool,
    pub(super) connect_error: Option<Status>,
    /// Why it refuses an agent, or `""`
    pub(super) refusal: String,
    pub(super) keepalive_millis: i64,
    /// How each path's registration fails, when it does
    pub(super) path_error: Option<Status>,
    /// A path whose registration fails at once, though it holds its answers to the others
    pub(super) failing_path: Option<&'static str>,
    /// Why it refuses a path, `RejectionCauseUnspecified` when it doesn't
    pub(super) path_cause: Causes,
    /// The answer to each heartbeat, which it gives the number of
    pub(super) beat: Box<dyn FnMut(usize) -> Beat + Send>,
    /// Whether it leaves the chunks the agent streams to it unread
    pub(super) stalled: bool,
    /// Whether it's too old to have path notices
    pub(super) no_notices: bool,
    /// How a gateway before it answers a call, by the call's name, when it doesn't let the proxy
    pub(super) gateway: Gateway,

    /// Where the last call was sent, as `https://host`
    pub(super) origin: Option<String>,
    /// The calls it has got, by their names, with when, and the token each came with
    calls: Vec<(&'static str, Duration, Option<String>)>,
    pub(super) agents: Vec<RegisterAgentRequest>,
    paths: Vec<(Duration, RegisterPathRequest)>,
    pub(super) responses: Vec<(Duration, ScrapeResponse)>,
    pub(super) chunks: Vec<(Duration, ChunkedScrapeResponse)>,
    requests: Option<mpsc::UnboundedSender<Result<ScrapeRequest, Status>>>,
    /// Those of the agent registered last, which wait for it to read them, as a real proxy's do
    notices: Option<mpsc::UnboundedSender<Result<PathNotice, Status>>>,
    unread_notices: Option<mpsc::UnboundedReceiver<Result<PathNotice, Status>>>,
    ends: HashMap<&'static str, oneshot::Sender<End>>,
}

#[derive(Clone)]
pub(super) struct FakeProxy(Arc<Shared>);

struct Shared {
    network: Network,
    state: Mutex<State>,
    /// Whether it holds back its answers to registrations
    holding: watch::Sender<bool>,
}

pub(super) const REQUESTS: &str = "readRequestsFromProxy";
pub(super) const NOTICES: &str = "readPathNoticesFromProxy";
pub(super) const RESPONSES: &str = "writeResponsesToProxy";
pub(super) const CHUNKS: &str = "writeChunkedResponsesToProxy";

impl FakeProxy {
    pub(super) fn start(network: &Network, address: &str) -> Self {
        Self::start_as(network, address, |server| server)
    }

    /// Starts a proxy whose server is set up by `change`.
    pub(super) fn start_as(network: &Network, address: &str, change: impl FnOnce(Server) -> Server) -> Self {
        let state = State {
            agent_id: "7".to_owned(),
            filter_off: false,
            connect_error: None,
            refusal: String::new(),
            keepalive_millis: 0,
            path_error: None,
            failing_path: None,
            path_cause: Box::new(|_| PathRejectionCause::RejectionCauseUnspecified),
            beat: Box::new(|_| Beat::Valid),
            stalled: false,
            no_notices: false,
            gateway: Box::new(|_| None),
            origin: None,
            calls: Vec::new(),
            agents: Vec::new(),
            paths: Vec::new(),
            responses: Vec::new(),
            chunks: Vec::new(),
            requests: None,
            notices: None,
            unread_notices: None,
            ends: HashMap::new(),
        };
        let shared = Shared { network: network.clone(), state: Mutex::new(state), holding: watch::Sender::new(false) };
        let proxy = Self(Arc::new(shared));
        let (listener, connections) = mpsc::unbounded_channel();
        network.0.listeners.lock().unwrap().insert(address.to_owned(), listener);
        let before = proxy.clone();
        let gateway = layer_fn(move |proxy: Routes| {
            let before = before.clone();
            service_fn(move |request: http::Request<Body>| {
                let uri = request.uri();
                let call = uri.path().rsplit('/').next().unwrap_or_default();
                let answer = {
                    let mut state = before.state();
                    state.origin = Some(format!("{}://{}", uri.scheme().unwrap(), uri.authority().unwrap()));
                    (state.gateway)(call)
                };
                let mut proxy = proxy.clone();
                async move {
                    match answer {
                        Some(answer) => answer,
                        None => proxy.call(request).await.map_err(BoxError::from),
                    }
                }
            })
        });
        let server = change(Server::builder()).layer(gateway).add_service(ProxyServiceServer::new(proxy.clone()));
        tokio::spawn(server.serve_with_incoming(UnboundedReceiverStream::new(connections)));
        proxy
    }

    /// Has the proxy, which was started at `address`, take connections there over TLS alone.
    pub(super) fn over_tls(self, address: &str, tls: ServerConfig) -> Self {
        let tls = TlsAcceptor::from(Arc::new(tls));
        let (listener, mut connections) = mpsc::unbounded_channel();
        let server = self.0.network.0.listeners.lock().unwrap().insert(address.to_owned(), listener).unwrap();
        tokio::spawn(async move {
            while let Some(Ok(agent)) = connections.recv().await {
                let (accepting, server) = (tls.accept(agent), server.clone());
                tokio::spawn(async move {
                    let mut agent = accepting.await?;
                    let (mut ours, theirs) = duplex(64 * 1024);
                    let _ = server.send(Ok(theirs));
                    copy_bidirectional(&mut agent, &mut ours).await
                });
            }
        });
        self
    }

    pub(super) fn state(&self) -> MutexGuard<'_, State> {
        self.0.state.lock().unwrap()
    }

    /// Answers each registration of a path from now on with `cause`, accepting it for `RejectionCauseUnspecified`.
    pub(super) fn answer_paths(&self, cause: PathRejectionCause) {
        self.state().path_cause = Box::new(move |_| cause);
    }

    pub(super) fn accept_paths(&self) {
        self.answer_paths(PathRejectionCause::RejectionCauseUnspecified);
    }

    /// Fails each registration of a path from now on, or none.
    pub(super) fn fail_paths(&self, error: Option<Status>) {
        self.state().path_error = error;
    }

    pub(super) fn hold_answers_to_paths(&self, hold: bool) {
        self.0.holding.send_replace(hold);
    }

    pub(super) fn scrape(&self, request: ScrapeRequest) {
        self.state().requests.as_ref().expect("no agent reads requests").send(Ok(request)).unwrap();
    }

    pub(super) fn notify(&self, notice: PathNotice) {
        self.state().notices.as_ref().expect("no agent has registered").send(Ok(notice)).unwrap();
    }

    /// Ends the open stream of the call `name`.
    pub(super) fn end(&self, name: &str, how: End) {
        let mut state = self.state();
        match name {
            REQUESTS => end_with(state.requests.take(), how),
            NOTICES => end_with(state.notices.take(), how),
            _ => state.ends.remove(name).unwrap().send(how).unwrap(),
        }
    }

    /// When the agent made each call of `name`.
    pub(super) fn times_of(&self, name: &str) -> Vec<Duration> {
        self.state().calls.iter().filter(|(called, ..)| *called == name).map(|(_, at, _)| *at).collect()
    }

    pub(super) fn calls_without_token(&self, token: &str) -> Vec<&'static str> {
        let state = self.state();
        state.calls.iter().filter(|(.., given)| given.as_deref() != Some(token)).map(|(name, ..)| *name).collect()
    }

    /// The registrations of paths, with when the agent made each.
    pub(super) fn paths(&self) -> Vec<(Duration, RegisterPathRequest)> {
        self.state().paths.clone()
    }

    fn note<T>(&self, name: &'static str, request: &Request<T>) -> MutexGuard<'_, State> {
        let token = request.metadata().get("agent-token").map(|token| token.to_str().unwrap().to_owned());
        let at = self.0.network.now();
        let mut state = self.state();
        state.calls.push((name, at, token));
        state
    }

    /// Keeps the messages of a stream from the agent until a test ends it.
    async fn keep<T>(
        &self,
        name: &'static str,
        request: Request<Streaming<T>>,
        kept: fn(&mut State) -> &mut Vec<(Duration, T)>,
    ) -> Result<Response<()>, Status> {
        let (end, ended) = oneshot::channel();
        let stalled = {
            let mut state = self.note(name, &request);
            state.ends.insert(name, end);
            state.stalled && name == CHUNKS
        };
        let mut messages = request.into_inner();
        let keep = async {
            while !stalled && let Ok(Some(message)) = messages.message().await {
                kept(&mut self.state()).push((self.0.network.now(), message));
            }
            pending::<()>().await
        };
        tokio::select! {
            ended = ended => ended.unwrap_or(Ok(())).map(Response::new),
            () = keep => unreachable!(),
        }
    }
}

fn end_with<T>(stream: Option<mpsc::UnboundedSender<Result<T, Status>>>, how: End) {
    let stream = stream.expect("no agent reads the stream");
    if let Err(status) = how {
        assert!(stream.send(Err(status)).is_ok());
    }
}

type ToAgent<T> = UnboundedReceiverStream<Result<T, Status>>;

#[tonic::async_trait]
impl ProxyService for FakeProxy {
    async fn connect_agent(&self, request: Request<()>) -> Result<Response<()>, Status> {
        let state = self.note("connectAgent", &request);
        if let Some(error) = &state.connect_error {
            return Err(error.clone());
        }
        if state.filter_off {
            return Err(Status::failed_precondition("the filter is off"));
        }
        let mut answer = Response::new(());
        answer.metadata_mut().insert("agent-id", state.agent_id.parse().unwrap());
        Ok(answer)
    }

    async fn connect_agent_with_transport_filter_disabled(
        &self,
        request: Request<()>,
    ) -> Result<Response<AgentInfo>, Status> {
        let state = self.note("connectAgentWithTransportFilterDisabled", &request);
        if !state.filter_off {
            return Err(Status::failed_precondition("the filter is on"));
        }
        Ok(Response::new(AgentInfo { agent_id: state.agent_id.clone() }))
    }

    async fn register_agent(
        &self,
        request: Request<RegisterAgentRequest>,
    ) -> Result<Response<RegisterAgentResponse>, Status> {
        let mut state = self.note("registerAgent", &request);
        state.agents.push(request.into_inner());
        let (notices, unread) = mpsc::unbounded_channel();
        (state.notices, state.unread_notices) = (Some(notices), Some(unread));
        Ok(Response::new(RegisterAgentResponse {
            valid: state.refusal.is_empty(),
            reason: state.refusal.clone(),
            stream_keepalive_millis: state.keepalive_millis,
            ..Default::default()
        }))
    }

    async fn register_path(
        &self,
        request: Request<RegisterPathRequest>,
    ) -> Result<Response<RegisterPathResponse>, Status> {
        let at = self.0.network.now();
        self.note("registerPath", &request).paths.push((at, request.get_ref().clone()));
        if self.state().failing_path == Some(&request.get_ref().path) {
            return Err(Status::unavailable("gone"));
        }
        let mut holding = self.0.holding.subscribe();
        let _ = holding.wait_for(|holding| !holding).await;
        let mut state = self.state();
        if let Some(error) = &state.path_error {
            return Err(error.clone());
        }
        let cause = (state.path_cause)(&request.get_ref().path);
        let valid = cause == PathRejectionCause::RejectionCauseUnspecified;
        Ok(Response::new(RegisterPathResponse { valid, rejection_cause: cause.into(), ..Default::default() }))
    }

    async fn send_heart_beat(&self, request: Request<HeartBeatRequest>) -> Result<Response<HeartBeatResponse>, Status> {
        let beat = {
            let mut state = self.note("sendHeartBeat", &request);
            assert_eq!(request.get_ref().agent_id, state.agent_id);
            let count = state.calls.iter().filter(|(name, ..)| *name == "sendHeartBeat").count();
            (state.beat)(count)
        };
        match beat {
            Beat::Valid => Ok(Response::new(HeartBeatResponse { valid: true, ..Default::default() })),
            Beat::Unknown => Ok(Response::new(HeartBeatResponse { valid: false, reason: "no such agent".to_owned() })),
            Beat::Fails => Err(Status::new(Code::Unavailable, "no")),
            Beat::Unanswered => pending().await,
        }
    }

    type readRequestsFromProxyStream = ToAgent<ScrapeRequest>;

    async fn read_requests_from_proxy(
        &self,
        request: Request<AgentInfo>,
    ) -> Result<Response<Self::readRequestsFromProxyStream>, Status> {
        let (requests, stream) = mpsc::unbounded_channel();
        self.note(REQUESTS, &request).requests = Some(requests);
        Ok(Response::new(stream.into()))
    }

    type readPathNoticesFromProxyStream = ToAgent<PathNotice>;

    async fn read_path_notices_from_proxy(
        &self,
        request: Request<AgentInfo>,
    ) -> Result<Response<Self::readPathNoticesFromProxyStream>, Status> {
        let mut state = self.note(NOTICES, &request);
        if state.no_notices {
            return Err(Status::unimplemented("no such call"));
        }
        let unread = state.unread_notices.take().ok_or_else(|| Status::not_found("no such agent"))?;
        Ok(Response::new(unread.into()))
    }

    async fn write_responses_to_proxy(
        &self,
        request: Request<Streaming<ScrapeResponse>>,
    ) -> Result<Response<()>, Status> {
        self.keep(RESPONSES, request, |state| &mut state.responses).await
    }

    async fn write_chunked_responses_to_proxy(
        &self,
        request: Request<Streaming<ChunkedScrapeResponse>>,
    ) -> Result<Response<()>, Status> {
        self.keep(CHUNKS, request, |state| &mut state.chunks).await
    }

    async fn unregister_path(
        &self,
        _: Request<UnregisterPathRequest>,
    ) -> Result<Response<UnregisterPathResponse>, Status> {
        Err(not_an_agents_call())
    }

    async fn path_map_size(&self, _: Request<PathMapSizeRequest>) -> Result<Response<PathMapSizeResponse>, Status> {
        Err(not_an_agents_call())
    }

    type readDashboardRequestsFromProxyStream = ToAgent<DashboardRequest>;

    async fn read_dashboard_requests_from_proxy(
        &self,
        _: Request<AgentInfo>,
    ) -> Result<Response<Self::readDashboardRequestsFromProxyStream>, Status> {
        Err(not_an_agents_call())
    }

    async fn write_dashboard_updates_to_proxy(
        &self,
        _: Request<Streaming<DashboardUpdate>>,
    ) -> Result<Response<()>, Status> {
        Err(not_an_agents_call())
    }
}

fn not_an_agents_call() -> Status {
    Status::unimplemented("this agent has no reason to make the call")
}
