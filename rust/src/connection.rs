//! An agent's connection to a proxy, from its first call to the end of any of its streams.

use std::{
    collections::VecDeque,
    convert::Infallible,
    error, fmt,
    future::{pending, ready},
    pin::pin,
    sync::{Arc, Mutex, PoisonError},
    time::Duration,
};

use futures_util::{Stream, StreamExt, TryFutureExt, TryStreamExt, stream::FuturesUnordered};
use http_body_util::BodyExt;
use hyper_util::rt::TokioIo;
use tokio::{
    sync::mpsc,
    time::{Instant, sleep_until, timeout},
};
use tokio_stream::wrappers::ReceiverStream;
use tonic::{
    Code, Request, Response, Status, Streaming,
    body::Body,
    codegen::http,
    metadata::{Ascii, MetadataValue},
    service::{Interceptor, interceptor::InterceptedService},
    transport::Channel,
};
use tower::{ServiceExt, util::MapResponse};
use tracing::info;

use crate::{
    Agent,
    agent::Known,
    config::is_formatting,
    dial::{BoxError, Io, REACH_LIMIT, Redials, TakesNoCalls, Untried, dialer},
    log::{causes_of, describe, last_cause, with_causes},
    paths::{Paths, Standing},
    pb::{
        AgentInfo, ChunkedScrapeResponse, HeartBeatRequest, RegisterAgentRequest, ScrapeRequest, ScrapeResponse,
        duration_of, proxy_service_client::ProxyServiceClient,
    },
    tls,
};

/// The most each call to the proxy may take, but for the streams, once the agent has its ID.
const DEADLINE: Duration = Duration::from_secs(30);
/// The most the channel may take to make a connection. It makes some by itself, which no limit of the agent's covers.
/// More than [`REACH_LIMIT`], so that what the agent logs of the others is that.
const DIAL_LIMIT: Duration = Duration::from_secs(31);
/// How many times a call that the proxy never had is made again. nginx can ignore one as it closes a connection, the
/// channel can then drop it unsent, and nginx can refuse it on the next connection, but only once on each.
const MAX_RESENDS: u32 = 3;
/// How long the agent sends nothing before a heartbeat, and the most one may take. The JVM agent's default
/// (docs/AGENT_PROTOCOL.md).
const HEARTBEAT_INTERVAL: Duration = Duration::from_secs(5);
/// How many heartbeats in a row fail before the connection is taken for gone.
const MAX_HEARTBEAT_FAILURES: u32 = 3;
/// How late the proxy's keepalive on a stream may be before the stream's connection is taken for gone.
const KEEPALIVE_GRACE: Duration = Duration::from_secs(60);
/// How long a stream may be quiet when the proxy sends no keepalives: longer than any lasts, and a time the clock can hold.
const FOR_EVER: Duration = Duration::from_secs(100 * 365 * 24 * 60 * 60);
/// How many scrapes wait for one to end: as many as the proxy has in flight at once by default. One left on the stream
/// passes for new when it's read, though its client may have given up.
const MAX_WAITING_SCRAPES: usize = 1000;
/// The most characters of an agent's ID the agent takes.
const MAX_AGENT_ID_LENGTH: usize = 64;

/// The header the agent's token goes in, and the one its ID comes in.
const TOKEN_HEADER: &str = "agent-token";
const ID_HEADER: &str = "agent-id";
/// Where gRPC puts the details of an error, in base64.
const DETAILS_HEADER: &str = "grpc-status-details-bin";

type Answer = http::Response<Body>;
type Client = ProxyServiceClient<InterceptedService<MapResponse<Channel, fn(Answer) -> Answer>, WithToken>>;

/// `answer` without what tonic can't read. It panics on an error's details that aren't base64, which the agent has no use
/// for. And it takes the page that a gateway, such as nginx, answers a call with for a message, where without one it goes
/// by the HTTP status: a 404 is a call the gateway doesn't know.
fn readable(mut answer: Answer) -> Answer {
    answer.headers_mut().remove(DETAILS_HEADER);
    if answer.status() != http::StatusCode::OK {
        return answer.map(|_| Body::empty());
    }
    answer.map(|body| {
        Body::new(body.map_frame(|mut frame| {
            if let Some(trailers) = frame.trailers_mut() {
                trailers.remove(DETAILS_HEADER);
            }
            frame
        }))
    })
}

/// Adds the agent's token to each call.
#[derive(Clone)]
pub(crate) struct WithToken(Option<MetadataValue<Ascii>>);

impl Interceptor for WithToken {
    fn call(&mut self, mut request: Request<()>) -> Result<Request<()>, Status> {
        if let Some(token) = &self.0 {
            request.metadata_mut().insert(TOKEN_HEADER, token.clone());
        }
        Ok(request)
    }
}

/// What ended a connection, or an attempt at one, and which of its calls it came from.
pub(crate) struct Ended {
    pub(crate) step: &'static str,
    pub(crate) reason: Reason,
}

pub(crate) enum Reason {
    Connecting(BoxError),
    ClosedAtOnce,
    Unanswered(Duration),
    Failed(Status),
    StreamEnded,
    AgentRefused(String),
    BadId(&'static str),
    AgentUnknown(String),
    HeartbeatsFailed(Box<Reason>),
    WentQuiet(Duration),
    TakesNoCalls,
    NothingToServe,
}

impl Reason {
    /// What tells one failure from another: of what the proxy says, only its code, since its words can differ each time, as
    /// can how long the agent waited for an answer.
    pub(crate) fn kind(&self) -> String {
        match self {
            Self::Connecting(error) => last_cause(&**error),
            Self::Failed(status) => {
                let cause = error::Error::source(status).map(last_cause).unwrap_or_default();
                format!("{:?} {cause}", status.code())
            }
            Self::HeartbeatsFailed(last) => last.kind(),
            Self::Unanswered(_) => "unanswered".to_owned(),
            Self::AgentRefused(_) => "refused".to_owned(),
            Self::AgentUnknown(_) => "unknown".to_owned(),
            Self::ClosedAtOnce
            | Self::StreamEnded
            | Self::BadId(_)
            | Self::WentQuiet(_)
            | Self::TakesNoCalls
            | Self::NothingToServe => self.to_string(),
        }
    }

    /// Whether nothing answered as a proxy does, or a gateway before one, so that another of the name's addresses may.
    fn is_silence(&self) -> bool {
        match self {
            Self::Connecting(_) | Self::ClosedAtOnce | Self::Unanswered(_) => true,
            // A call that failed with its connection has that as its cause, and one that was answered has none
            Self::Failed(status) => error::Error::source(status).is_some(),
            _ => false,
        }
    }
}

impl From<Status> for Reason {
    /// Why a call failed. One that needs another connection may be refused it.
    fn from(status: Status) -> Self {
        let is_refused = causes_of(&status).any(|cause| cause.is::<TakesNoCalls>());
        if is_refused || was_not_taken(&status) { Self::TakesNoCalls } else { Self::Failed(status) }
    }
}

/// Whether a call failed without the proxy ever having it, so it can be made again.
fn was_not_had(status: &Status) -> bool {
    was_not_taken(status) || was_refused(status)
}

/// Whether a call failed because its connection had stopped taking calls. Either the channel hadn't sent it yet, or the
/// other side, in closing the connection, said it won't answer it.
fn was_not_taken(status: &Status) -> bool {
    causes_of(status).any(|cause| {
        cause.downcast_ref().is_some_and(hyper::Error::is_canceled)
            || cause.downcast_ref::<h2::Error>().is_some_and(|error| {
                error.is_remote() && error.is_go_away() && error.reason() == Some(h2::Reason::NO_ERROR)
            })
    })
}

/// Whether a call was refused before anything was done for it, though its connection takes others. nginx refuses one that
/// comes before the agent has acknowledged its settings, when it's set to read less of a call ahead than it does by default.
fn was_refused(status: &Status) -> bool {
    causes_of(status)
        .filter_map(|cause| cause.downcast_ref::<h2::Error>())
        .any(|error| error.is_remote() && error.reason() == Some(h2::Reason::REFUSED_STREAM))
}

impl fmt::Display for Reason {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Connecting(error) => f.write_str(&describe(&**error)),
            Self::ClosedAtOnce => f.write_str("the connection was closed as soon as it was made"),
            Self::Unanswered(deadline) => write!(f, "no answer in {deadline:?}"),
            Self::Failed(status) => {
                let text = format!("{:?}: {}", status.code(), status.message());
                f.write_str(&with_causes(text, error::Error::source(status)))
            }
            Self::StreamEnded => f.write_str("the proxy ended the stream"),
            Self::AgentRefused(reason) => write!(f, "the proxy refused the agent: {reason}"),
            Self::BadId(problem) => write!(f, "the ID the proxy gave the agent {problem}"),
            Self::AgentUnknown(reason) => write!(f, "the proxy no longer knows the agent: {reason}"),
            Self::HeartbeatsFailed(last) => write!(f, "{MAX_HEARTBEAT_FAILURES} heartbeats in a row failed: {last}"),
            Self::WentQuiet(longest) => write!(f, "the proxy sent nothing in {longest:?}, not even a keepalive"),
            Self::TakesNoCalls => TakesNoCalls.fmt(f),
            Self::NothingToServe => f.write_str("the proxy refused every path"),
        }
    }
}

/// The answer to a call, or why there is none.
pub(crate) async fn answer_to<T>(
    step: &'static str,
    call: impl Future<Output = Result<Response<T>, Status>>,
) -> Result<Response<T>, Ended> {
    answer_within(DEADLINE, step, call).await
}

async fn answer_within<T>(
    deadline: Duration,
    step: &'static str,
    call: impl Future<Output = Result<Response<T>, Status>>,
) -> Result<Response<T>, Ended> {
    within(deadline, call, Reason::from).await.map_err(|reason| Ended { step, reason })
}

/// What `asked` gives, or why it gives nothing: it `failed`, or there was no answer by the deadline.
async fn within<T, E>(
    deadline: Duration,
    asked: impl Future<Output = Result<T, E>>,
    failed: impl FnOnce(E) -> Reason,
) -> Result<T, Reason> {
    timeout(deadline, asked).await.map_err(|_| Reason::Unanswered(deadline))?.map_err(failed)
}

/// The next message of a stream that `step` opened, or how the stream ended.
pub(crate) async fn next_of<T>(
    step: &'static str,
    messages: &mut (impl Stream<Item = Result<T, Reason>> + Unpin),
) -> Result<T, Ended> {
    let reason = match messages.next().await {
        Some(Ok(message)) => return Ok(message),
        Some(Err(reason)) => reason,
        None => Reason::StreamEnded,
    };
    Err(Ended { step, reason })
}

/// A message that carries a scrape's result, or a part of one, to the proxy, on a stream of its own kind.
trait ResultMessage: Send + Sized + 'static {
    const STEP: &'static str;

    /// What keeps a quiet stream open.
    fn keepalive() -> Self;

    /// The call that streams the messages, which the proxy answers as it ends the stream.
    fn write(
        client: Client,
        messages: ReceiverStream<Self>,
    ) -> impl Future<Output = Result<Response<()>, Status>> + Send;
}

impl ResultMessage for ScrapeResponse {
    const STEP: &'static str = "writeResponsesToProxy";

    fn keepalive() -> Self {
        Self { keepalive: true, ..Default::default() }
    }

    async fn write(mut client: Client, messages: ReceiverStream<Self>) -> Result<Response<()>, Status> {
        client.write_responses_to_proxy(messages).await
    }
}

impl ResultMessage for ChunkedScrapeResponse {
    const STEP: &'static str = "writeChunkedResponsesToProxy";

    fn keepalive() -> Self {
        Self { keepalive: true, ..Default::default() }
    }

    async fn write(mut client: Client, messages: ReceiverStream<Self>) -> Result<Response<()>, Status> {
        client.write_chunked_responses_to_proxy(messages).await
    }
}

/// Where scrapes' results go, each as the messages that carry it.
struct Results {
    whole: mpsc::Sender<Vec<ScrapeResponse>>,
    chunked: mpsc::Sender<Vec<ChunkedScrapeResponse>>,
}

pub(crate) struct Connection<'a> {
    pub(crate) agent: &'a Agent,
    /// The index of the proxy it's to.
    pub(crate) proxy: usize,
    /// What [`call`](Self::call) makes each call with.
    client: Client,
    redials: Arc<Redials>,
    /// The ID the proxy gave the agent, for this connection.
    pub(crate) agent_id: String,
    /// How long either side leaves a stream quiet, if the proxy said.
    keepalive: Option<Duration>,
    /// When the agent last sent something the proxy counts as word from it.
    last_sent: Mutex<Instant>,
}

impl<'a> Connection<'a> {
    /// Connects to a proxy, and registers the agent and its paths, in one attempt.
    pub(crate) async fn open(
        agent: &'a Agent,
        proxy: usize,
        known: &mut Known,
    ) -> Result<(Self, Vec<Standing>), Ended> {
        let mut connection = Self::reach(agent, proxy, known).await?;
        connection.register().await?;
        let standings = Paths::register(&connection, known).await?;
        Ok((connection, standings))
    }

    /// Connects to a proxy at the first of its name's addresses where something answers, as grpc-go and grpc-java do.
    /// The addresses share the attempt's time, so several where nothing does hold up the next proxy no longer than one.
    async fn reach(agent: &'a Agent, proxy: usize, known: &mut Known) -> Result<Self, Ended> {
        let untried = Untried::default();
        let mut failed = None;
        loop {
            let ended = match Self::reach_next(agent, proxy, known, &untried).await {
                Err(ended) if ended.reason.is_silence() => ended,
                answered => return answered,
            };
            // The first is the one to tell of: the next may be one that TCP can't connect to, which it had gone on from
            let first = failed.take().unwrap_or(ended);
            if !untried.has_any() {
                return Err(first);
            }
            failed = Some(first);
        }
    }

    /// Connects to a proxy at one of the addresses that are `untried`, and gets the agent's ID from it.
    async fn reach_next(agent: &'a Agent, proxy: usize, known: &mut Known, untried: &Untried) -> Result<Self, Ended> {
        let redials = Arc::<Redials>::default();
        let client = connect(agent, proxy, untried, redials.clone()).await?;
        let last_sent = Mutex::new(Instant::now());
        let mut connection =
            Self { agent, proxy, client, redials, agent_id: String::new(), keepalive: None, last_sent };
        let is_filter_off = &mut known.filter_off[proxy];
        connection.agent_id = connection.new_id(is_filter_off, untried).await?;
        // Its ID goes in each call, and otherwise belongs to the connection it came on
        if *is_filter_off {
            connection.redials.allow();
        }
        Ok(connection)
    }

    /// An ID for the agent, from the proxy. The call for it depends on whether the proxy's transport filter is on, and the
    /// proxy refuses the other, which is how the agent finds out.
    async fn new_id(&self, is_filter_off: &mut bool, untried: &Untried) -> Result<String, Ended> {
        let id = match self.ask_for_id(*is_filter_off, untried.share()).await {
            // The connection's first call
            Err(Ended { step, reason: Reason::TakesNoCalls }) => Err(Ended { step, reason: Reason::ClosedAtOnce }),
            Err(Ended { reason: Reason::Failed(status), .. }) if status.code() == Code::FailedPrecondition => {
                *is_filter_off = !*is_filter_off;
                self.ask_for_id(*is_filter_off, untried.share()).await
            }
            answer => answer,
        }?;
        match agent_id_problem(&id) {
            Some(problem) => Err(Ended { step: "connectAgent", reason: Reason::BadId(problem) }),
            None => Ok(id),
        }
    }

    async fn ask_for_id(&self, is_filter_off: bool, limit: Duration) -> Result<String, Ended> {
        if is_filter_off {
            let ask =
                |mut client: Client, ()| async move { client.connect_agent_with_transport_filter_disabled(()).await };
            let answer = answer_within(limit, "connectAgentWithTransportFilterDisabled", self.call((), ask)).await?;
            return Ok(answer.into_inner().agent_id);
        }
        let call = self.call((), |mut client, ()| async move { client.connect_agent(()).await });
        let answer = answer_within(limit, "connectAgent", call).await?;
        let id = answer.metadata().get(ID_HEADER).and_then(|id| id.to_str().ok());
        Ok(id.unwrap_or_default().to_owned())
    }

    async fn register(&mut self) -> Result<(), Ended> {
        let step = "registerAgent";
        let settings = &self.agent.settings;
        let request = RegisterAgentRequest {
            agent_id: self.agent_id.clone(),
            launch_id: settings.launch_id.clone(),
            agent_name: settings.name.clone(),
            host_name: settings.host_name.clone(),
            consolidated: settings.consolidated,
            proxy_endpoints: self.agent.proxies.iter().map(|proxy| proxy.address.to_string()).collect(),
            current_endpoint_index: self.proxy.try_into().unwrap_or(i32::MAX),
            path_notices: true,
            stream_keepalives: true,
            dashboard_relay: false,
        };
        let call = self.call(request, |mut client, request| async move { client.register_agent(request).await });
        let answer = answer_to(step, call).await?.into_inner();
        if !answer.valid {
            return Err(Ended { step, reason: Reason::AgentRefused(answer.reason) });
        }
        self.keepalive = duration_of(answer.stream_keepalive_millis);
        Ok(())
    }

    /// Makes a call, and makes it again if the proxy never had it. If its connection takes no more, as nginx has one take
    /// 1,000, it goes out over another, or if the agent may not have one, that ends this.
    pub(crate) async fn call<R: Clone, T, F: Future<Output = Result<Response<T>, Status>>>(
        &self,
        request: R,
        call: impl Fn(Client, R) -> F,
    ) -> Result<Response<T>, Status> {
        let mut resends = 0;
        loop {
            match call(self.client.clone(), request.clone()).await {
                Err(status) if resends < MAX_RESENDS && was_not_had(&status) => resends += 1,
                answer => return answer,
            }
        }
    }

    /// The messages of a stream from the proxy, opened as the first is asked for. The proxy's answer to the call can come
    /// only with the first message, which may be long in coming.
    ///
    /// The proxy leaves no stream quiet for longer than its keepalives are apart, so one that is has lost its connection
    /// with nothing to say so. The heartbeats needn't show it: with the proxy's transport filter off, they may go over a
    /// newer connection by then.
    pub(crate) fn messages_of<T>(
        &self,
        call: impl Future<Output = Result<Response<Streaming<T>>, Status>>,
    ) -> impl Stream<Item = Result<T, Reason>> {
        let longest = self.keepalive.map_or(FOR_EVER, |keepalive| keepalive + KEEPALIVE_GRACE);
        let messages = call.map_ok(Response::into_inner).try_flatten_stream();
        tokio_stream::StreamExt::timeout(messages, longest).map(move |message| {
            message.map_or(Err(Reason::WentQuiet(longest)), |message| message.map_err(Reason::from))
        })
    }

    /// Answers the proxy's scrapes, and keeps the agent's paths, until a stream ends.
    pub(crate) async fn serve(&self, standings: Vec<Standing>, known: &mut Known) -> Ended {
        let _connected = self.agent.status.connected();
        let served = standings.iter().filter(|standing| matches!(standing, Standing::Served)).count();
        let (proxy, agent_id) = (self.agent.status.proxy_endpoint(), &self.agent_id);
        info!(proxy, agent_id, paths = served, "The agent is connected");

        let (whole, responses) = mpsc::channel(1);
        let (chunked, chunks) = mpsc::channel(1);
        // Each goes on until the connection ends, so none is a task that would outlast it
        let Err(ended) = tokio::select! {
            ended = self.answer_scrapes(Results { whole, chunked }) => ended,
            ended = self.write(responses) => ended,
            ended = self.write(chunks) => ended,
            ended = Paths::new(self, standings, known).serve() => ended,
            ended = self.send_heartbeats() => ended,
            () = self.redials.refused() => Err(Ended { step: "connecting", reason: Reason::TakesNoCalls }),
        };
        ended
    }

    /// Runs the scrapes the proxy asks for, a few at once.
    async fn answer_scrapes(&self, results: Results) -> Result<Infallible, Ended> {
        let call =
            self.call(self.info(), |mut client, agent| async move { client.read_requests_from_proxy(agent).await });
        let mut requests = pin!(self.messages_of(call).try_filter(|request| ready(!request.keepalive)));
        let mut waiting = VecDeque::new();
        let mut running = FuturesUnordered::new();
        loop {
            while running.len() < self.agent.settings.max_concurrent_scrapes
                && let Some((request, arrived)) = waiting.pop_front()
            {
                running.push(self.answer_scrape(request, arrived, &results));
            }
            tokio::select! {
                request = next_of("readRequestsFromProxy", &mut requests), if waiting.len() < MAX_WAITING_SCRAPES => {
                    waiting.push_back((request?, Instant::now()));
                }
                Some(()) = running.next() => {}
            }
        }
    }

    async fn answer_scrape(&self, request: ScrapeRequest, arrived: Instant, results: &Results) {
        let result = self.agent.scrape(&request, arrived).await;
        // Neither fails while the connection lasts
        if result.is_chunked() {
            let _ = results.chunked.send(result.into_chunks(&self.agent_id, request.scrape_id)).await;
        } else {
            let _ = results.whole.send(vec![result.into_response(&self.agent_id, request.scrape_id)]).await;
        }
    }

    /// Streams the messages of each of `results`, one result's after another's, never mixed.
    async fn write<T: ResultMessage>(&self, results: mpsc::Receiver<Vec<T>>) -> Result<Infallible, Ended> {
        // Only one call at a time has it
        let results = tokio::sync::Mutex::new(results);
        let call = self.call(&results, |client, results| async move {
            // One at a time, so a message waits here, and not in memory, for a proxy that is slow to read
            let (messages, outgoing) = mpsc::channel(1);
            let mut results = results.lock().await;
            // The proxy answers only as it ends the stream, which may be while a message waits
            tokio::select! {
                how = T::write(client, outgoing.into()) => how,
                never = self.feed(&mut results, messages) => match never {},
            }
        });
        Err(Ended { step: T::STEP, reason: call.await.map_or_else(Reason::from, |_| Reason::StreamEnded) })
    }

    /// Sends each result's messages, and a keepalive whenever the stream has been quiet for as long as the proxy said.
    async fn feed<T: ResultMessage>(
        &self,
        results: &mut mpsc::Receiver<Vec<T>>,
        messages: mpsc::Sender<T>,
    ) -> Infallible {
        loop {
            // A proxy that asks for no keepalives would take one for a result
            let quiet = self.keepalive.unwrap_or(Duration::MAX);
            match timeout(quiet, results.recv()).await {
                Ok(Some(result)) => {
                    for message in result {
                        let _ = messages.send(message).await;
                        self.note_sent();
                    }
                }
                // No more to come, so there's nothing to do but wait for the connection to end
                Ok(None) => pending().await,
                Err(_) => {
                    let _ = messages.send(T::keepalive()).await;
                }
            }
        }
    }

    /// Tells the proxy the agent is there whenever nothing else has for a while, until the proxy doesn't know the agent, or
    /// doesn't answer.
    async fn send_heartbeats(&self) -> Result<Infallible, Ended> {
        let step = "sendHeartBeat";
        let mut failures = 0;
        loop {
            self.until_quiet().await;
            match self.send_heartbeat().await {
                Ok(()) => failures = 0,
                Err(reason @ Reason::AgentUnknown(_)) => return Err(Ended { step, reason }),
                Err(reason) => {
                    failures += 1;
                    if failures == MAX_HEARTBEAT_FAILURES {
                        return Err(Ended { step, reason: Reason::HeartbeatsFailed(Box::new(reason)) });
                    }
                }
            }
        }
    }

    /// Takes one that fails for answered if the agent sent something else meanwhile: a heartbeat waits behind a result, and
    /// a slow link that is still taking one isn't gone.
    async fn send_heartbeat(&self) -> Result<(), Reason> {
        self.note_sent();
        let started = self.last_sent();
        let request = HeartBeatRequest { agent_id: self.agent_id.clone() };
        let call = self.call(request, |mut client, request| async move { client.send_heart_beat(request).await });
        match within(HEARTBEAT_INTERVAL, call, Reason::from).await.map(Response::into_inner) {
            Ok(answer) if answer.valid => Ok(()),
            Ok(answer) => Err(Reason::AgentUnknown(answer.reason)),
            Err(_) if self.last_sent() > started => Ok(()),
            Err(reason) => Err(reason),
        }
    }

    /// Waits until the agent has sent nothing for a while.
    async fn until_quiet(&self) {
        loop {
            let due = self.last_sent() + HEARTBEAT_INTERVAL;
            if Instant::now() >= due {
                return;
            }
            sleep_until(due).await;
        }
    }

    fn last_sent(&self) -> Instant {
        *self.last_sent.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// Puts off the next heartbeat, for a message the proxy counts as word from the agent. A stream's keepalive isn't one.
    pub(crate) fn note_sent(&self) {
        *self.last_sent.lock().unwrap_or_else(PoisonError::into_inner) = Instant::now();
    }

    pub(crate) fn info(&self) -> AgentInfo {
        AgentInfo { agent_id: self.agent_id.clone() }
    }
}

async fn connect(agent: &Agent, proxy: usize, untried: &Untried, redials: Arc<Redials>) -> Result<Client, Ended> {
    let failed = |reason| Ended { step: "connecting", reason };
    let proxy = &agent.proxies[proxy];
    let dialing = agent.dial.dial(&proxy.address, untried);
    let first = within(REACH_LIMIT, dialing, Reason::Connecting).await.map_err(failed)?;
    let tls = proxy.tls.clone();
    let dialer = dialer(agent.dial.clone(), proxy.address.clone(), first, redials).and_then(|io| secured(io, tls));
    let endpoint = proxy.endpoint.clone().connect_timeout(DIAL_LIMIT);
    let connecting = endpoint.connect_with_connector(dialer);
    let channel =
        within(untried.share(), connecting, |error| Reason::Connecting(error.into())).await.map_err(failed)?;
    let channel = channel.map_response(readable as fn(Answer) -> Answer);
    Ok(ProxyServiceClient::with_interceptor(channel, WithToken(agent.settings.token.clone())))
}

/// `io` with TLS over it, if the proxy is reached with `tls`.
async fn secured(io: TokioIo<Box<dyn Io>>, tls: Option<tls::Client>) -> Result<TokioIo<Box<dyn Io>>, BoxError> {
    match tls {
        Some(tls) => Ok(TokioIo::new(tls.connect(io.into_inner()).await?)),
        None => Ok(io),
    }
}

/// Why the agent can't take `id` as its ID, which goes in the agent's log, and in every message.
fn agent_id_problem(id: &str) -> Option<&'static str> {
    let is_unprintable = |c: char| c.is_control() || matches!(c, '\u{2028}' | '\u{2029}') || is_formatting(c);
    if id.trim().is_empty() {
        Some("is missing or blank")
    } else if id.chars().count() > MAX_AGENT_ID_LENGTH {
        Some("is too long")
    } else if id.contains(is_unprintable) {
        Some("holds a control or formatting character")
    } else {
        None
    }
}
