//! The agent's paths on a connection: those it serves, and those it waits for.

use std::{collections::BTreeSet, convert::Infallible, future::pending, pin::pin, time::Duration};

use futures_util::{
    StreamExt, TryFutureExt, TryStreamExt,
    stream::{self, FuturesUnordered},
};
use tokio::time::{Instant, sleep_until};
use tonic::Code;
use tracing::{debug, info, warn};

use crate::{
    agent::Known,
    connection::{Connection, Ended, Reason, answer_to, next_of},
    log::{shown, warn_if},
    pb::{PathNotice, PathRejectionCause, RegisterPathRequest, RegisterPathResponse},
    scrape::IN_PROCESS,
};

/// How long a path the agent doesn't have waits for its first retry, and its second; each wait after that is twice the
/// last. The JVM agent's defaults (docs/AGENT_PROTOCOL.md).
const RETRY_WAIT: Duration = Duration::from_secs(10);
const MAX_RETRY_WAIT: Duration = Duration::from_secs(5 * 60);
/// How many paths the agent asks for at once. It can have thousands, or lose them together, and the proxy allows a
/// connection 64 open calls, its streams and heartbeats among them.
pub(crate) const MAX_ASKED_AT_ONCE: usize = 16;

/// How a path stands on a connection.
#[derive(Debug, PartialEq)]
pub(crate) enum Standing {
    Served,
    /// The agent asks for it now and then, until the proxy takes it, or refuses it for good.
    Waiting(Wait),
    /// The proxy refused it for good, so it isn't asked for again.
    Refused,
}

#[derive(Debug, Default, PartialEq)]
pub(crate) struct Wait {
    /// How often it has been asked for since the agent began to wait, or last heard that it's free.
    tries: u32,
    /// When it's asked for next, or `None` while the agent is asking.
    due: Option<Instant>,
    /// Whether the proxy has sent a notice of it since the agent last asked for it, and one that it's free.
    is_noticed: bool,
    is_free: bool,
}

/// Whether what a path was refused for can clear while the agent stays connected.
pub(crate) fn is_retryable(cause: i32) -> bool {
    matches!(
        PathRejectionCause::try_from(cause),
        Ok(PathRejectionCause::HeldByAnotherIdentity
            | PathRejectionCause::ConsolidationMismatch
            | PathRejectionCause::HeldByAnotherAgent
            | PathRejectionCause::PathFull
            | PathRejectionCause::PathBudgetFull)
    )
}

/// Why the proxy refused a path, as the protocol names it. A later proxy's causes are all one.
fn cause_name(cause: i32) -> &'static str {
    PathRejectionCause::try_from(cause).map_or("UNKNOWN", |cause| cause.as_str_name())
}

pub(crate) struct Paths<'a> {
    connection: &'a Connection<'a>,
    known: &'a mut Known,
    /// By the paths' indexes, as are those due to be asked for.
    standings: Vec<Standing>,
    due: BTreeSet<(Instant, usize)>,
}

impl<'a> Paths<'a> {
    /// Asks for every path as the agent connects, and returns how each stands. It asks for several at once: over a slow
    /// link, an agent with thousands would take minutes to ask for one after another. The first call to fail ends the
    /// rest.
    pub(crate) async fn register(connection: &Connection<'_>, known: &mut Known) -> Result<Vec<Standing>, Ended> {
        let are_lost: Vec<_> = known.lost_at.iter().map(|lost_at| !lost_at.is_empty()).collect();
        let mut standings: Vec<_> = are_lost.iter().map(|_| Standing::Refused).collect();
        let asked = are_lost
            .into_iter()
            .enumerate()
            .map(|(index, is_lost)| ask_for(connection, index, is_lost).map_ok(move |answer| (index, answer)));
        let mut answers = pin!(stream::iter(asked).buffer_unordered(MAX_ASKED_AT_ONCE));
        while let Some((index, answer)) = answers.try_next().await? {
            if answer.valid {
                known.lost_at[index].remove(&connection.proxy);
                standings[index] = Standing::Served;
                continue;
            }
            note_if_held(connection, known, index, &answer);
            note_refusal(connection, known, &connection.agent.paths[index].name, &answer);
            if is_retryable(answer.rejection_cause) {
                standings[index] = Standing::Waiting(Wait::default());
            }
        }
        any_left(&standings)?;
        Ok(standings)
    }

    pub(crate) fn new(connection: &'a Connection<'a>, standings: Vec<Standing>, known: &'a mut Known) -> Self {
        let mut paths = Self { connection, known, standings, due: BTreeSet::new() };
        for index in 0..paths.standings.len() {
            paths.schedule(index);
        }
        paths
    }

    /// Asks for the paths the agent waits for as each falls due, and reads what the proxy says of them, until the
    /// connection ends.
    pub(crate) async fn serve(mut self) -> Result<Infallible, Ended> {
        let connection = self.connection;
        let call = connection.call(connection.info(), |mut client, agent| async move {
            client.read_path_notices_from_proxy(agent).await
        });
        let mut notices = pin!(connection.messages_of(call).or_else(|reason| async move {
            match reason {
                // The proxy is older than the notices, or something before it doesn't know the call, and the agent works
                // without them
                Reason::Failed(status) if status.code() == Code::Unimplemented => pending().await,
                reason => Err(reason),
            }
        }));
        let mut asking = FuturesUnordered::new();
        loop {
            while asking.len() < MAX_ASKED_AT_ONCE
                && let Some(index) = self.next_due()
            {
                let is_lost = !self.known.lost_at[index].is_empty();
                asking.push(async move { (index, ask_for(connection, index, is_lost).await) });
            }
            tokio::select! {
                notice = next_of("readPathNoticesFromProxy", &mut notices) => self.take_notice(notice?),
                Some((index, answer)) = asking.next() => self.take_answer(index, answer)?,
                () = self.until_due(), if asking.len() < MAX_ASKED_AT_ONCE => {}
            }
        }
    }

    /// Waits until the next path is due, for ever when none is.
    async fn until_due(&self) {
        match self.due.first() {
            Some((due, _)) => sleep_until(*due).await,
            None => pending().await,
        }
    }

    fn wait_of(&mut self, index: usize) -> Option<&mut Wait> {
        match &mut self.standings[index] {
            Standing::Waiting(wait) => Some(wait),
            _ => None,
        }
    }

    /// Sets when a path is asked for next: at once if it's free, or else after the wait its tries have come to.
    fn schedule(&mut self, index: usize) {
        let Standing::Waiting(wait) = &mut self.standings[index] else { return };
        if let Some(due) = wait.due.take() {
            self.due.remove(&(due, index));
        }
        let mut due = Instant::now();
        if wait.is_free {
            wait.tries = 0;
        } else {
            let doublings = wait.tries.saturating_sub(1);
            due += RETRY_WAIT.saturating_mul(2u32.saturating_pow(doublings)).min(MAX_RETRY_WAIT);
        }
        wait.due = Some(due);
        self.due.insert((due, index));
    }

    /// The next path that is due, which the agent is asking for from now on.
    fn next_due(&mut self) -> Option<usize> {
        let (_, index) = self.due.first().filter(|(due, _)| *due <= Instant::now()).copied()?;
        self.due.pop_first();
        let wait = self.wait_of(index)?;
        *wait = Wait { tries: wait.tries, ..Default::default() };
        Some(index)
    }

    /// Takes the answer to a path the agent waited for, or returns why it ends the connection.
    fn take_answer(&mut self, index: usize, answer: Result<RegisterPathResponse, Ended>) -> Result<(), Ended> {
        let is_noticed = self.wait_of(index).is_some_and(|wait| wait.is_noticed);
        let (cause, error) = match answer {
            Err(ended) if matches!(ended.reason, Reason::AgentUnknown(_)) => return Err(ended),
            // Says nothing of the path, and if the connection is gone, its streams say so
            Err(ended) => ("", ended.reason.to_string()),
            Ok(answer) if answer.valid && !is_noticed => {
                self.accepted(index);
                return Ok(());
            }
            Ok(answer) if !answer.valid && !is_retryable(answer.rejection_cause) => {
                return self.refused(index, &answer);
            }
            // An accepted one doesn't settle it when a notice came meanwhile: notices come on another stream, so this one
            // can be of a later takeover. Asking again tells.
            Ok(answer) => {
                note_if_held(self.connection, self.known, index, &answer);
                (cause_name(answer.rejection_cause), answer.reason)
            }
        };
        let path = &self.connection.agent.paths[index].name;
        debug!(path, cause, error = ?shown(&error), "The agent still waits for a path");
        if let Some(wait) = self.wait_of(index) {
            wait.tries += 1;
        }
        self.schedule(index);
        Ok(())
    }

    /// Takes the proxy's word that a path the agent waited for is the agent's.
    fn accepted(&mut self, index: usize) {
        self.standings[index] = Standing::Served;
        self.known.lost_at[index].remove(&self.connection.proxy);
        let path = &self.connection.agent.paths[index].name;
        info!(path, "The proxy took a path the agent was waiting for");
    }

    /// Gives up a path for the connection, or the connection too if the path was its last. If it was lost it still is, so
    /// the next connection only reclaims it: another agent may serve it by then.
    fn refused(&mut self, index: usize, answer: &RegisterPathResponse) -> Result<(), Ended> {
        self.standings[index] = Standing::Refused;
        note_refusal(self.connection, self.known, &self.connection.agent.paths[index].name, answer);
        any_left(&self.standings)
    }

    /// Takes the proxy's word that another agent took a path from this one, or that none serves it any more. Either way the
    /// path is lost here, until the proxy takes the agent's reclaim of it: the proxy keeps only its last notice of a path,
    /// so the second can come without the first. The second also comes for a path the proxy refused the agent, which may
    /// never have had it. A reclaim does for that one too: it takes the path only if no other agent got it first.
    fn take_notice(&mut self, notice: PathNotice) {
        // A keepalive has no path
        let Some(index) = self.connection.agent.paths.iter().position(|path| path.name == notice.path) else { return };
        let was_served = self.standings[index] == Standing::Served;
        if was_served {
            self.standings[index] = Standing::Waiting(Wait::default());
        }
        let Some(wait) = self.wait_of(index) else { return }; // The proxy has refused it for good
        let PathNotice { held_by_agent_name: name, held_by_agent_id: id, .. } = notice;
        let holder = if name.is_empty() { id } else { name };
        wait.is_noticed = true;
        wait.is_free = holder.is_empty();
        // One being asked for, which has no time due, is scheduled once it's answered
        let is_due = was_served || (wait.is_free && wait.due.is_some());
        self.lose(index, holder);
        if is_due {
            self.schedule(index);
        }
    }

    /// Notes that a path is lost to `holder`, or is lost and free if that's `""`.
    fn lose(&mut self, index: usize, holder: String) {
        let Connection { agent, proxy, .. } = self.connection;
        let path = &agent.paths[index].name;
        let lost_at = &mut self.known.lost_at[index];
        if holder.is_empty() {
            info!(path, "No agent serves a path the agent was waiting for; asking for it");
        } else if lost_at.get(proxy) != Some(&holder) {
            // The proxy says who has a path each time it refuses the agent's reclaim. Each takeover is news, not a failure
            // that repeats, so it's always a warning.
            let (by, proxy) = (shown(&holder), agent.status.proxy_endpoint());
            warn!(path, ?by, proxy, "Another agent took a path, which this one takes back once it's free");
        }
        lost_at.insert(*proxy, holder);
    }
}

/// Notes that a path is lost to another agent, if the proxy refused it for that: the notice that says who has it can come
/// too late for this connection to read.
fn note_if_held(connection: &Connection<'_>, known: &mut Known, index: usize, answer: &RegisterPathResponse) {
    if answer.rejection_cause == i32::from(PathRejectionCause::HeldByAnotherAgent) {
        known.lost_at[index].entry(connection.proxy).or_default();
    }
}

/// Warns that the proxy refused the agent a path, unless it did less than 10 minutes ago for the same cause.
fn note_refusal(connection: &Connection<'_>, known: &mut Known, path: &str, answer: &RegisterPathResponse) {
    let (cause, reason) = (cause_name(answer.rejection_cause), shown(&answer.reason));
    let (retried, proxy) = (is_retryable(answer.rejection_cause), connection.agent.status.proxy_endpoint());
    let is_news = known.warnings.is_news(connection.proxy, path, cause);
    warn_if!(is_news, path, cause, ?reason, retried, proxy, "The proxy refused a path");
}

/// Fails a connection on which the proxy has refused every path for good.
fn any_left(standings: &[Standing]) -> Result<(), Ended> {
    if standings.iter().all(|standing| *standing == Standing::Refused) {
        return Err(Ended { step: "registerPath", reason: Reason::NothingToServe });
    }
    Ok(())
}

/// Asks the proxy for a path, which it takes from an agent that serves it. But one that another agent took, here or at
/// another proxy, is asked for only if no other agent serves it now, or the two would take it from each other.
async fn ask_for(connection: &Connection<'_>, index: usize, is_lost: bool) -> Result<RegisterPathResponse, Ended> {
    let step = "registerPath";
    let path = &connection.agent.paths[index];
    let request = RegisterPathRequest {
        agent_id: connection.agent_id.clone(),
        path: path.name.clone(),
        labels: path.labels.clone(),
        target_url: IN_PROCESS.to_owned(),
        path_source: "STATIC".to_owned(),
        reclaim: is_lost,
    };
    let call = connection.call(request, |mut client, request| async move { client.register_path(request).await });
    let answer = answer_to(step, call).await?.into_inner();
    if answer.rejection_cause == i32::from(PathRejectionCause::InvalidAgent) {
        // The proxy has dropped the agent, and answers its every registration so, which says nothing of the path
        return Err(Ended { step, reason: Reason::AgentUnknown(answer.reason) });
    }
    connection.note_sent();
    Ok(answer)
}
