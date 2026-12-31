--------------------------- MODULE ProxyRegistry ---------------------------
(***************************************************************************)
(* The proxy's agent registry, path map, and scrape-request lifecycle.     *)
(*                                                                         *)
(* Models, at the granularity of their locks and atomic operations:        *)
(*   AgentContextManager  -- the agentId -> AgentContext map               *)
(*   AgentContext         -- validity, request queue, notifier channel,    *)
(*                           invalidate() and its drain                    *)
(*   ProxyPathManager     -- addPath (after registerPath's out-of-lock     *)
(*                           lookup, addValidatedPath's                    *)
(*                           synchronized(pathMap) block, and its removal  *)
(*                           of the contexts it orphaned, once it lets go  *)
(*                           of the lock), removePath,                     *)
(*                           removeFromPathManager                         *)
(*   ScrapeRequestManager -- tracked scrapes, the ownership check on the   *)
(*                           lookup that completes, CAS completion        *)
(*   Proxy.removeAgentContext -- the three-step teardown                   *)
(*   ScrapeDispatch       -- one HTTP handler per scrape                   *)
(*   ProxyServiceImpl.readRequestsFromProxy -- the per-agent reader loop,  *)
(*                           and, with the transport filter disabled, a    *)
(*                           stream naming another agent's agentId, its    *)
(*                           identity check, and its finally's removal     *)
(*   Path notices and reclaims -- the notice takeOverPath queues for a     *)
(*                           displaced agent of another launch, its       *)
(*                           delivery, and the agent's reclaim, which the  *)
(*                           proxy refuses while a live agent of another   *)
(*                           launch holds the path, telling it again, on   *)
(*                           the connection it was told on or one it       *)
(*                           reconnects with; invalidate() drops a         *)
(*                           connection's unread notices                   *)
(*                                                                         *)
(* Heartbeats, stream keepalives, chunking, metrics, and the event bus    *)
(* are abstracted away: a keepalive changes no state, as the reader that  *)
(* sends one just waits again. So are the notices that a path is free and *)
(* the waiting list that sends them, which only bring a reclaim forward:  *)
(* the reclaim loop retries without them.                                 *)
(* Eviction and transport termination both reach removeAgentContext, as   *)
(* does a connect on a connection its agent has left, which a reverse     *)
(* proxy kept open (AgentConnection.agentForConnect), so all three are    *)
(* the nondeterministic Disconnect action, that connect's new context     *)
(* being another connection's Connect.                                    *)
(***************************************************************************)
EXTENDS Naturals, Sequences, FiniteSets, TLC

CONSTANTS
    Conns,          \* agent connections; each gets its own AgentContext / agentId
    Paths,          \* scrape paths agents may register
    Identities,     \* per-agent auth identities
    Launches,       \* agent launch ids; a reconnect keeps its launch, so two connections of one launch are one agent
    Modes,          \* the agent.consolidated settings a connection may have: BOOLEAN, or {FALSE} for exclusive paths only
    Scrapes,        \* scrape requests; one HTTP handler each
    NoConn,         \* model value: "no connection"
    UseTimeout,     \* FALSE disables the HTTP handler's timeout, so liveness proves no scrape is stranded
    CheckOwnership, \* FALSE removes isScrapeOwnedByConnection, to see TLC catch the cross-agent answer
    SameLookup,     \* FALSE checks ownership on a lookup of its own before assignScrapeResults, as before
                    \* October #21's fix, to see TLC catch an answer for a scrape tracked between the two
    StreamSameLookup, \* FALSE checks a stream's identity on a lookup of its own, streams a second, and removes by
                    \* agentId, as before November #14's fix, to see TLC catch a stream acting on another identity
    UseReclaim,     \* TRUE has the proxy tell a displaced agent of another launch, which then registers the path
                    \* only as a reclaim; FALSE models agents and proxies predating notices
    CheckHolder,    \* FALSE drops the proxy's refusal of a reclaim while a live agent of another launch holds the
                    \* path, as a proxy predating the flag ignores it, to see TLC catch the reclaim displacing it
    KeepTold,       \* FALSE has the agent forget its taken-over paths as it reconnects, as before it kept them, to see
                    \* TLC catch the reconnect registering one the usual way
    DropGone,       \* FALSE has a consolidated registration join the path's agents that are gone, as before November 26
                    \* #2's fix, to see TLC catch the path keeping a gone agent's labels under another identity
    DropStale,      \* FALSE has a consolidated registration join its own launch's other connections on the path, an
                    \* older connection's late one included, as before December 16 #1's fix, to see TLC catch the path
                    \* holding two live connections of one agent
    CheckNewer,     \* FALSE lets an exclusive registration from a connection older than one of its launch on the path
                    \* take the path from it, as before the proxy refused one, to see TLC catch it
    RemoveOrphans   \* FALSE leaves a context a registration orphans invalidated but registered, as before November 26
                    \* #3's fix, to see TLC catch a scrape it was sent waiting on an agent that has left it

ASSUME UseTimeout \in BOOLEAN /\ CheckOwnership \in BOOLEAN /\ SameLookup \in BOOLEAN /\ StreamSameLookup \in BOOLEAN
ASSUME UseReclaim \in BOOLEAN /\ CheckHolder \in BOOLEAN /\ KeepTold \in BOOLEAN
ASSUME DropGone \in BOOLEAN /\ DropStale \in BOOLEAN /\ CheckNewer \in BOOLEAN /\ RemoveOrphans \in BOOLEAN
ASSUME Modes \subseteq BOOLEAN /\ Modes # {}

VARIABLES
    \* Fixed per connection at Init, so TLC explores every mix of identities and modes.
    ident,          \* [Conns -> Identities]
    consol,         \* [Conns -> Modes]  RegisterAgentRequest.consolidated
    launch,         \* [Conns -> Launches] RegisterAgentRequest.launchId

    \* AgentContext and its lifecycle
    phase,          \* [Conns -> {"unborn","live","ctxRemoved","swept","gone"}]
    inMgr,          \* SUBSET Conns: keys of AgentContextManager.agentContextMap
    valid,          \* [Conns -> BOOLEAN]: valid && notifier open (invalidate() flips both)
    draining,       \* [Conns -> BOOLEAN]: invalidate()'s drain loop is running
    queue,          \* [Conns -> Seq(Scrapes)]: scrapeRequestQueue
    tokens,         \* [Conns -> Nat]: buffered Units in scrapeRequestNotifier
    reading,        \* [Conns -> SUBSET Scrapes]: polled by the reader, not yet emitted
    agentHas,       \* [Conns -> SUBSET Scrapes]: delivered to the agent, not yet answered

    \* ProxyPathManager
    regPending,     \* SUBSET (Conns \X Paths): registerPath past its out-of-lock lookup
    pathMap,        \* [Paths -> [consolidated, identity, labels, ctxs]]; ctxs = {} means absent. labels is the identity
                    \* of the agent whose registration the entry's labels came from
    pathCount,      \* [Conns -> Nat]: pathCounts
    orphaned,       \* SUBSET Conns: contexts a registration orphaned, which addPath removes once it lets go of the lock

    \* HTTP handlers and ScrapeRequestManager
    hstate,         \* [Scrapes -> {"idle","picked","tracked","enqueued","awaiting","done"}]
    target,         \* [Scrapes -> Conns \cup {NoConn}]
    tracked,        \* SUBSET Scrapes: keys of scrapeRequestMap
    result,         \* [Scrapes -> {"none","agent","disconnected","cancelled"}]
    completedBy,    \* [Scrapes -> Conns \cup {NoConn}]: the agent whose answer won the CAS
    checked,        \* SUBSET (Conns \X Scrapes): answers past a separate owner check, not yet applied (~SameLookup)

    \* readRequestsFromProxy with the transport filter disabled, naming another connection's agentId
    rsPhase,        \* [Conns -> {"idle","checked","open","notFound"}]: that stream's progress
    rsOf,           \* [Conns -> Conns \cup {NoConn}]: the connection whose agentId it named

    \* Path notices and reclaims
    notices,        \* [Conns -> SUBSET Paths]: AgentContext's unread notices that another agent took the path
    told,           \* [Launches -> SUBSET Paths]: each agent's taken-over paths (their AgentPathManager.paths entries),
                    \* which its reconnects keep
    heard,          \* [Launches -> SUBSET Paths]: a ghost, told as it would be had no reconnect forgotten any of it,
                    \* for ReconnectReclaims to state without assuming KeepTold
    regReclaim      \* SUBSET (Conns \X Paths): the registrations in regPending sent as reclaims

connVars  == <<phase, inMgr, valid, draining, queue, tokens, reading, agentHas>>
pathVars  == <<regPending, pathMap, pathCount, orphaned>>
scrapeVars == <<hstate, target, tracked, result, completedBy, checked>>
streamVars == <<rsPhase, rsOf>>
noticeVars == <<notices, told, heard, regReclaim>>
vars == <<ident, consol, launch, connVars, pathVars, scrapeVars, streamVars, noticeVars>>

AnyIdentity == CHOOSE i \in Identities : TRUE

Absent == [consolidated |-> FALSE, identity |-> AnyIdentity, labels |-> AnyIdentity, ctxs |-> {}]

-----------------------------------------------------------------------------
(* Helpers *)

\* ScrapeRequestWrapper.complete: only the first completion wins the CAS.
Complete(s, r, by) ==
    IF result[s] = "none"
    THEN /\ result' = [result EXCEPT ![s] = r]
         /\ completedBy' = [completedBy EXCEPT ![s] = by]
    ELSE UNCHANGED <<result, completedBy>>

\* The proxy failing a set of requests itself (failAllScrapeRequests).
FailAll(S, r) ==
    /\ result' = [s \in Scrapes |-> IF s \in S /\ result[s] = "none" THEN r ELSE result[s]]
    /\ UNCHANGED completedBy

Remove(seq, s) == SelectSeq(seq, LAMBDA x : x # s)

\* The owner check on a response RPC (isScrapeOwnedByConnection), which assignScrapeResults applies to the wrapper it
\* completes.
OwnedBy(s, c) == ~CheckOwnership \/ target[s] = c

\* The order the proxy made the connections' contexts in, for those of one launch: agentIds rise with each context
\* (AgentContext's AGENT_ID_GENERATOR), and an agent opens a connection only once it has left the one before, so Connect
\* opens a launch's connections in this order. ConsolidatedJoin compares agentIds as Older does.
Rank == CHOOSE f \in [Conns -> 1..Cardinality(Conns)] : \A x, y \in Conns : x # y => f[x] # f[y]
Older(o, c) == Rank[o] < Rank[c]

-----------------------------------------------------------------------------
(* Agent connection lifecycle *)

\* AgentConnection, as its transport is ready or a connect renews it, or connectAgentWithTransportFilterDisabled: a new
\* AgentContext, as the agent clears its state (AgentPathManager.clear).
Connect(c) ==
    /\ phase[c] = "unborn"
    /\ \A o \in Conns : launch[o] = launch[c] /\ Older(o, c) => phase[o] # "unborn"
    /\ phase' = [phase EXCEPT ![c] = "live"]
    /\ inMgr' = inMgr \cup {c}
    /\ valid' = [valid EXCEPT ![c] = TRUE]
    /\ told' = IF KeepTold THEN told ELSE [told EXCEPT ![launch[c]] = {}]
    /\ UNCHANGED <<ident, consol, launch, streamVars, draining, queue, tokens, reading, agentHas, pathVars, scrapeVars,
                   notices, heard, regReclaim>>

\* removeAgentContext step 1: removeFromContextManager, which invalidates the context, and its unread notices with it.
\* Losing the transport also loses whatever the agent was scraping: a reconnect is a connection of its own.
RemoveCtx(c) ==
    /\ phase' = [phase EXCEPT ![c] = "ctxRemoved"]
    /\ inMgr' = inMgr \ {c}
    /\ valid' = [valid EXCEPT ![c] = FALSE]
    /\ draining' = [draining EXCEPT ![c] = TRUE]
    /\ agentHas' = [agentHas EXCEPT ![c] = {}]
    /\ notices' = [notices EXCEPT ![c] = {}]

Disconnect(c) ==
    /\ phase[c] = "live"
    /\ RemoveCtx(c)
    /\ UNCHANGED <<ident, consol, launch, streamVars, queue, tokens, reading, pathVars, scrapeVars, told, heard,
                   regReclaim>>

\* removeAgentContext step 2: removeFromPathManager sweeps every path by agentId.
SweepPaths(c) ==
    /\ phase[c] = "ctxRemoved"
    /\ phase' = [phase EXCEPT ![c] = "swept"]
    /\ pathMap' = [p \in Paths |->
                    IF c \in pathMap[p].ctxs
                    THEN IF pathMap[p].ctxs = {c} THEN Absent
                         ELSE [pathMap[p] EXCEPT !.ctxs = @ \ {c}]
                    ELSE pathMap[p]]
    /\ pathCount' = [pathCount EXCEPT ![c] = 0]
    /\ UNCHANGED <<ident, consol, launch, streamVars, inMgr, valid, draining, queue, tokens, reading, agentHas, regPending,
                   orphaned, scrapeVars, noticeVars>>

\* removeAgentContext step 3: failAllScrapeRequests for the agent's tracked scrapes.
FailScrapes(c) ==
    /\ phase[c] = "swept"
    /\ phase' = [phase EXCEPT ![c] = "gone"]
    /\ FailAll({s \in tracked : target[s] = c}, "disconnected")
    /\ UNCHANGED <<ident, consol, launch, streamVars, inMgr, valid, draining, queue, tokens, reading, agentHas, pathVars,
                   hstate, target, tracked, checked, noticeVars>>

\* invalidate()'s drain loop: poll a queued request and fail it with agent-disconnected.
Drain(c) ==
    /\ draining[c]
    /\ queue[c] # << >>
    /\ queue' = [queue EXCEPT ![c] = Tail(@)]
    /\ Complete(Head(queue[c]), "disconnected", NoConn)
    /\ UNCHANGED <<ident, consol, launch, streamVars, phase, inMgr, valid, draining, tokens, reading, agentHas, pathVars,
                   hstate, target, tracked, checked, noticeVars>>

DrainEnd(c) ==
    /\ draining[c]
    /\ queue[c] = << >>
    /\ draining' = [draining EXCEPT ![c] = FALSE]
    /\ UNCHANGED <<ident, consol, launch, streamVars, phase, inMgr, valid, queue, tokens, reading, agentHas, pathVars, scrapeVars,
                   noticeVars>>

-----------------------------------------------------------------------------
(* Path registration *)

\* registerPath's out-of-lock getAgentContext() lookup succeeded. The agent sends a path it was told was taken over as a
\* reclaim, by whichever route registers it (AgentPathManager.doRegisterPath). It sends a discovery edit as a reclaim
\* too, which the model leaves an ordinary registration: a reclaim only refuses more.
RegisterStart(c, p) ==
    /\ c \in inMgr
    /\ <<c, p>> \notin regPending
    /\ regPending' = regPending \cup {<<c, p>>}
    /\ regReclaim' = IF UseReclaim /\ p \in told[launch[c]] THEN regReclaim \cup {<<c, p>>} ELSE regReclaim
    /\ UNCHANGED <<ident, consol, launch, streamVars, connVars, pathMap, pathCount, orphaned, scrapeVars, notices, told,
                   heard>>

\* The agent's reclaim loop tries a taken-over path again, as a reclaim, until the proxy accepts it.
Reclaim(c, p) ==
    /\ p \in told[launch[c]]
    /\ RegisterStart(c, p)

\* addValidatedPath: the synchronized(pathMap) block, which may run after the context was torn down.
RegisterLocked(c, p) ==
    /\ <<c, p>> \in regPending
    /\ regPending' = regPending \ {<<c, p>>}
    /\ regReclaim' = regReclaim \ {<<c, p>>}
    /\ LET e       == pathMap[p]
           others  == e.ctxs \ {c}
           already == c \in e.ctxs
           \* conflictRejection: the path's mode differs, or a live agent of another identity serves it.
           conflict ==
               \/ e.ctxs # {} /\ e.consolidated # consol[c]
               \/ e.ctxs # {} /\ e.identity # ident[c] /\ \E o \in others : valid[o]
           \* reclaimRejection: a reclaim waits while a live agent of another launch holds the exclusive path.
           heldByOtherLaunch == \E o \in others : valid[o] /\ launch[o] # launch[c]
           heldOff == CheckHolder /\ <<c, p>> \in regReclaim /\ ~consol[c] /\ heldByOtherLaunch
           \* lockedRejection refuses a registration from a connection its agent has left, sent before it left it, while
           \* a newer connection of its launch serves the path (ConsolidatedJoin.supersededReason): joining a
           \* consolidated path beside that one held two connections of one agent, and taking an exclusive one from it
           \* orphaned it, either way leaving the path to a connection that never answers.
           superseded == (IF consol[c] THEN DropStale ELSE CheckNewer)
                         /\ \E o \in others : valid[o] /\ launch[o] = launch[c] /\ Older(c, o)
           rejected == ~valid[c] \/ conflict \/ heldOff \/ superseded
           \* lockedRejection reaches reclaimRejection only past the validity, conflict, and superseded checks, and a
           \* reclaim refused there is told again that the path is taken (tellHolder). The agent's told can lack the
           \* path by then: a registration of its own launch, on another connection, may have taken the path back after
           \* the reclaim started, and lost it again.
           toldAgain == valid[c] /\ ~conflict /\ ~superseded /\ heldOff
           \* ConsolidatedJoin: a consolidated registration takes the path's agents that are gone, invalidated but not
           \* yet swept, off the path and their counts first, and the path starts afresh, with the registering agent's
           \* labels, when none is left. Joined as they were, they kept the path's labels, another identity's perhaps.
           gone == IF consol[c] /\ DropGone THEN {o \in others : ~valid[o]} ELSE {}
           \* It takes its own launch's older live connections off too, the stale ones its agent has left, as an
           \* exclusive registration takes every agent off. Joined beside them, each scrape of the path waited on a
           \* connection that would never answer until its eviction.
           stale == IF consol[c] /\ DropStale THEN {o \in others : valid[o] /\ launch[o] = launch[c] /\ Older(o, c)}
                    ELSE {}
           kept == e.ctxs \ (gone \cup stale)
           \* A displaced agent left with no paths is invalidated inside the lock when it is a stale connection of the
           \* registering agent's launch, an orphan, and removed once the lock is let go of (RemoveOrphan). One of
           \* another launch stays connected without paths: invalidating it only made it reconnect and displace the
           \* registering agent in turn. A consolidated registration displaces only its stale connections.
           newCount == [x \in Conns |->
                          IF x = c THEN IF already THEN pathCount[x] ELSE pathCount[x] + 1
                          ELSE IF (~consol[c] /\ x \in others) \/ x \in gone \/ x \in stale THEN pathCount[x] - 1
                          ELSE pathCount[x]]
           displaced == IF consol[c] THEN stale ELSE others
           orphans == {o \in displaced : newCount[o] = 0 /\ valid[o] /\ launch[o] = launch[c]}
           \* takeOverPath tells each displaced agent of another launch, which stays connected, that the path is taken.
           tellees == IF UseReclaim /\ ~consol[c] THEN {o \in others : valid[o] /\ launch[o] # launch[c]} ELSE {}
       IN IF rejected
          THEN /\ notices' = IF toldAgain THEN [notices EXCEPT ![c] = @ \cup {p}] ELSE notices
               /\ UNCHANGED <<connVars, pathMap, pathCount, orphaned, told, heard>>
          ELSE /\ pathMap' = [pathMap EXCEPT ![p] =
                                [consolidated |-> consol[c],
                                 identity     |-> ident[c],
                                 labels       |-> IF consol[c] /\ kept # {} THEN e.labels ELSE ident[c],
                                 ctxs         |-> IF consol[c] THEN kept \cup {c} ELSE {c}]]
               /\ pathCount' = newCount
               /\ orphaned' = IF RemoveOrphans THEN orphaned \cup orphans ELSE orphaned
               /\ valid' = [x \in Conns |-> IF x \in orphans THEN FALSE ELSE valid[x]]
               /\ draining' = [x \in Conns |-> IF x \in orphans THEN TRUE ELSE draining[x]]
               \* The registering agent forgets an unread notice about the path (forgetPathNotice), and, as the proxy's
               \* answer reaches it, stops counting the path as taken over. An orphan loses its unread notices, as
               \* invalidate() clears them and ends its notices stream, as RemoveCtx does for a removed context.
               /\ notices' = [x \in Conns |->
                                IF x \in tellees THEN notices[x] \cup {p}
                                ELSE IF x = c THEN notices[x] \ {p}
                                ELSE IF x \in orphans THEN {}
                                ELSE notices[x]]
               /\ told' = [told EXCEPT ![launch[c]] = @ \ {p}]
               /\ heard' = [heard EXCEPT ![launch[c]] = @ \ {p}]
               /\ UNCHANGED <<phase, inMgr, queue, tokens, reading, agentHas>>
    /\ UNCHANGED <<ident, consol, launch, streamVars, scrapeVars>>

\* unregisterPath from a connected agent (ProxyPathManager.removePath). It drops the agent from the path the way
\* SweepPaths does (dropAgentFromPath), so an exclusive path, which only ever holds one context, goes with it.
Unregister(c, p) ==
    /\ phase[c] = "live"
    /\ c \in pathMap[p].ctxs
    /\ pathMap' = [pathMap EXCEPT ![p] = IF @.ctxs = {c} THEN Absent ELSE [@ EXCEPT !.ctxs = @ \ {c}]]
    /\ pathCount' = [pathCount EXCEPT ![c] = @ - 1]
    /\ UNCHANGED <<ident, consol, launch, streamVars, connVars, regPending, orphaned, scrapeVars, noticeVars>>

\* addPath, once addValidatedPath lets go of the path map's lock, removes each context the registration orphaned
\* (Proxy.removeAgentContextIfCurrent), as a disconnect does, unless a disconnect removed it first. Its scrapes then
\* fail at once: invalidated alone, it stayed registered, and a scrape it had been sent waited on an agent that had
\* left the connection, for an eviction or a timeout.
RemoveOrphan(c) ==
    /\ c \in orphaned
    /\ orphaned' = orphaned \ {c}
    /\ IF c \in inMgr
       THEN RemoveCtx(c) /\ UNCHANGED <<queue, tokens, reading>>
       ELSE UNCHANGED <<connVars, notices>>
    /\ UNCHANGED <<ident, consol, launch, streamVars, regPending, pathMap, pathCount, scrapeVars, told, heard,
                   regReclaim>>

\* readPathNoticesFromProxy delivers an unread notice, and the agent counts the path as taken over.
NoticeEmit(c, p) ==
    /\ phase[c] = "live"
    /\ p \in notices[c]
    /\ notices' = [notices EXCEPT ![c] = @ \ {p}]
    /\ told' = [told EXCEPT ![launch[c]] = @ \cup {p}]
    /\ heard' = [heard EXCEPT ![launch[c]] = @ \cup {p}]
    /\ UNCHANGED <<ident, consol, launch, streamVars, connVars, pathVars, scrapeVars, regReclaim>>

-----------------------------------------------------------------------------
(* One HTTP scrape handler per scrape id *)

\* processRequestsBasedOnPath: look the path up, refuse it when every context is invalid, and pick an agent.
HttpStart(s) ==
    /\ hstate[s] = "idle"
    /\ \E p \in Paths :
        /\ \E v \in pathMap[p].ctxs : valid[v]
        /\ \E c \in pathMap[p].ctxs :
            /\ target' = [target EXCEPT ![s] = c]
            /\ hstate' = [hstate EXCEPT ![s] = "picked"]
    /\ UNCHANGED <<ident, consol, launch, streamVars, connVars, pathVars, tracked, result, completedBy, checked, noticeVars>>

\* tryAddToScrapeRequestMap (the in-flight limit is not modeled).
HttpTrack(s) ==
    /\ hstate[s] = "picked"
    /\ hstate' = [hstate EXCEPT ![s] = "tracked"]
    /\ tracked' = tracked \cup {s}
    /\ UNCHANGED <<ident, consol, launch, streamVars, connVars, pathVars, target, result, completedBy, checked, noticeVars>>

\* writeScrapeRequest part 1: scrapeRequestQueue.add (the backlog cap is not modeled).
HttpEnqueue(s) ==
    /\ hstate[s] = "tracked"
    /\ queue' = [queue EXCEPT ![target[s]] = Append(@, s)]
    /\ hstate' = [hstate EXCEPT ![s] = "enqueued"]
    /\ UNCHANGED <<ident, consol, launch, streamVars, phase, inMgr, valid, draining, tokens, reading, agentHas, pathVars,
                   target, tracked, result, completedBy, checked, noticeVars>>

\* writeScrapeRequest part 2: notifier.send. On a closed channel it takes the request back out of the queue (if the
\* drain hasn't already) and the handler answers agent-disconnected; its finally untracks the scrape.
HttpSend(s) ==
    /\ hstate[s] = "enqueued"
    /\ LET c == target[s] IN
         IF valid[c]
         THEN /\ tokens' = [tokens EXCEPT ![c] = @ + 1]
              /\ hstate' = [hstate EXCEPT ![s] = "awaiting"]
              /\ UNCHANGED <<queue, tracked>>
         ELSE /\ queue' = [queue EXCEPT ![c] = Remove(@, s)]
              /\ hstate' = [hstate EXCEPT ![s] = "done"]
              /\ tracked' = tracked \ {s}
              /\ UNCHANGED tokens
    /\ UNCHANGED <<ident, consol, launch, streamVars, phase, inMgr, valid, draining, reading, agentHas, pathVars,
                   target, result, completedBy, checked, noticeVars>>

\* awaitCompleted returns because the request completed; the finally untracks it.
HttpFinish(s) ==
    /\ hstate[s] = "awaiting"
    /\ result[s] # "none"
    /\ hstate' = [hstate EXCEPT ![s] = "done"]
    /\ tracked' = tracked \ {s}
    /\ UNCHANGED <<ident, consol, launch, streamVars, connVars, pathVars, target, result, completedBy, checked, noticeVars>>

\* awaitCompleted times out.
HttpTimeout(s) ==
    /\ UseTimeout
    /\ hstate[s] = "awaiting"
    /\ result[s] = "none"
    /\ hstate' = [hstate EXCEPT ![s] = "done"]
    /\ tracked' = tracked \ {s}
    /\ UNCHANGED <<ident, consol, launch, streamVars, connVars, pathVars, target, result, completedBy, checked, noticeVars>>

-----------------------------------------------------------------------------
(* readRequestsFromProxy and the agent *)

\* readScrapeRequest: receive a Unit (buffered ones survive close), then poll the queue, which the drain may have
\* emptied. isStillAwaited drops a request its handler no longer tracks.
Read(c) ==
    /\ phase[c] \in {"live", "ctxRemoved", "swept"}
    /\ tokens[c] > 0
    /\ tokens' = [tokens EXCEPT ![c] = @ - 1]
    /\ IF queue[c] = << >>
       THEN UNCHANGED <<queue, reading>>
       ELSE /\ queue' = [queue EXCEPT ![c] = Tail(@)]
            /\ reading' = IF Head(queue[c]) \in tracked
                          THEN [reading EXCEPT ![c] = @ \cup {Head(queue[c])}]
                          ELSE reading
    /\ UNCHANGED <<ident, consol, launch, streamVars, phase, inMgr, valid, draining, agentHas, pathVars, scrapeVars, noticeVars>>

\* emit() reaches the agent.
Emit(c, s) ==
    /\ s \in reading[c]
    /\ phase[c] = "live"
    /\ reading' = [reading EXCEPT ![c] = @ \ {s}]
    /\ agentHas' = [agentHas EXCEPT ![c] = @ \cup {s}]
    /\ UNCHANGED <<ident, consol, launch, streamVars, phase, inMgr, valid, draining, queue, tokens, pathVars, scrapeVars,
                   noticeVars>>

\* emit() is cancelled: the reader fails the request (finding 14).
EmitCancelled(c, s) ==
    /\ s \in reading[c]
    /\ reading' = [reading EXCEPT ![c] = @ \ {s}]
    /\ IF s \in tracked THEN Complete(s, "cancelled", NoConn) ELSE UNCHANGED <<result, completedBy>>
    /\ UNCHANGED <<ident, consol, launch, streamVars, phase, inMgr, valid, draining, queue, tokens, agentHas, pathVars,
                   hstate, target, tracked, checked, noticeVars>>

\* The agent answers a scrape it was sent (writeResponsesToProxy -> assignScrapeResults, which checks the owner on the
\* wrapper it completes). A connection the proxy invalidated but hasn't removed, an orphan, may still answer, but
\* nothing promises it will, since its agent has left it: Fairness covers only a valid connection's.
Respond(c, s) ==
    /\ phase[c] = "live"
    /\ s \in agentHas[c]
    /\ agentHas' = [agentHas EXCEPT ![c] = @ \ {s}]
    /\ IF s \in tracked /\ OwnedBy(s, c) THEN Complete(s, "agent", c) ELSE UNCHANGED <<result, completedBy>>
    /\ UNCHANGED <<ident, consol, launch, streamVars, phase, inMgr, valid, draining, queue, tokens, reading, pathVars,
                   hstate, target, tracked, checked, noticeVars>>

\* A connected agent answers a scrape id it was never sent. Scrape ids come from one process-wide counter, so any
\* agent can name any scrape, one not yet tracked included. assignScrapeResults checks the owner on the wrapper it
\* completes, in one step: an id that isn't tracked has no owner, so its answer is dropped (a no-op, left out here).
Forge(c, s) ==
    /\ SameLookup
    /\ phase[c] = "live"
    /\ s \in tracked
    /\ s \notin agentHas[c]
    /\ IF OwnedBy(s, c) THEN Complete(s, "agent", c) ELSE UNCHANGED <<result, completedBy>>
    /\ UNCHANGED <<ident, consol, launch, streamVars, connVars, pathVars, hstate, target, tracked, checked, noticeVars>>

\* Before October #21's fix, the check and the completion were two lookups. The check read the scrape map on its own,
\* and let an id it didn't find through...
ForgeCheck(c, s) ==
    /\ ~SameLookup
    /\ phase[c] = "live"
    /\ s \notin agentHas[c]
    /\ <<c, s>> \notin checked
    /\ s \notin tracked \/ OwnedBy(s, c)
    /\ checked' = checked \cup {<<c, s>>}
    /\ UNCHANGED <<ident, consol, launch, streamVars, connVars, pathVars, hstate, target, tracked, result, completedBy,
                   noticeVars>>

\* ...and assignScrapeResults looked the id up again, completing whatever scrape was tracked under it by then.
ForgeApply(c, s) ==
    /\ <<c, s>> \in checked
    /\ checked' = checked \ {<<c, s>>}
    /\ IF s \in tracked THEN Complete(s, "agent", c) ELSE UNCHANGED <<result, completedBy>>
    /\ UNCHANGED <<ident, consol, launch, streamVars, connVars, pathVars, hstate, target, tracked, noticeVars>>

-----------------------------------------------------------------------------
(* readRequestsFromProxy with the transport filter disabled, naming another connection's agentId *)

\* With the transport filter disabled there is no connection agentId to compare, so a caller may name any agentId,
\* one not yet assigned included (agentIds count up), and the identity check is the only binding. One connection,
\* the Intruder, runs at most one such stream at a time, of another connection's context; a connection's stream of its
\* own is Read and Emit, and the end of that one is Disconnect. Connections are interchangeable and Init tries every mix
\* of identities, so one intruder covers them all, at half the states of letting each connection intrude. Contexts are
\* never reused, so removing a context by its agentId and removing that context object coincide here: what the model
\* separates is the lookup the check, the stream, and the removal each act on.
Intruder == CHOOSE c \in Conns : TRUE

\* The stream looks the context up once, before its try/finally (readableAgentContext): NOT_FOUND and PERMISSION_DENIED
\* end the call with nothing to clean up, so only a found context of the caller's identity is ever streamed.
StreamOpen(a, b) ==
    /\ StreamSameLookup
    /\ a # b
    /\ phase[a] = "live"
    /\ rsPhase[a] = "idle"
    /\ b \in inMgr
    /\ ident[b] = ident[a]
    /\ rsPhase' = [rsPhase EXCEPT ![a] = "open"]
    /\ rsOf' = [rsOf EXCEPT ![a] = b]
    /\ UNCHANGED <<ident, consol, launch, connVars, pathVars, scrapeVars, noticeVars>>

\* Before November #14's fix, readRequestsDenial checked the identity on a lookup of its own, and let an agentId it
\* didn't find through...
StreamCheck(a, b) ==
    /\ ~StreamSameLookup
    /\ a # b
    /\ phase[a] = "live"
    /\ rsPhase[a] = "idle"
    /\ b \notin inMgr \/ ident[b] = ident[a]
    /\ rsPhase' = [rsPhase EXCEPT ![a] = "checked"]
    /\ rsOf' = [rsOf EXCEPT ![a] = b]
    /\ UNCHANGED <<ident, consol, launch, connVars, pathVars, scrapeVars, noticeVars>>

\* ...and the try looked it up again, streaming whatever context it found then, or throwing NOT_FOUND, after which the
\* finally still removed the agentId.
StreamLookup(a) ==
    /\ rsPhase[a] = "checked"
    /\ rsPhase' = [rsPhase EXCEPT ![a] = IF rsOf[a] \in inMgr THEN "open" ELSE "notFound"]
    /\ UNCHANGED <<ident, consol, launch, connVars, pathVars, scrapeVars, rsOf, noticeVars>>

\* The stream ends, and with the transport filter disabled its finally removes the context it named, if that is still
\* registered: removeAgentContextIfCurrent on the context streamed, or, before the fix, removeAgentContext on the
\* agentId. The rest of the teardown is SweepPaths and FailScrapes, as after a Disconnect.
StreamClose(a) ==
    /\ rsPhase[a] \in {"open", "notFound"}
    /\ IF rsOf[a] \in inMgr
       THEN RemoveCtx(rsOf[a]) /\ UNCHANGED <<queue, tokens, reading>>
       ELSE UNCHANGED <<connVars, notices>>
    /\ rsPhase' = [rsPhase EXCEPT ![a] = "idle"]
    /\ rsOf' = [rsOf EXCEPT ![a] = NoConn]
    /\ UNCHANGED <<ident, consol, launch, pathVars, scrapeVars, told, heard, regReclaim>>

-----------------------------------------------------------------------------

Init ==
    /\ ident \in [Conns -> Identities]
    /\ consol \in [Conns -> Modes]
    \* One connection's launch is fixed: the others' then cover being of its launch or not, and a relabeling of
    \* Launches checks nothing new. (TLC's symmetry reduction would do the same but is unsound for liveness.)
    /\ launch \in {f \in [Conns -> Launches] : f[CHOOSE c \in Conns : TRUE] = CHOOSE l \in Launches : TRUE}
    /\ phase = [c \in Conns |-> "unborn"]
    /\ inMgr = {}
    /\ valid = [c \in Conns |-> FALSE]
    /\ draining = [c \in Conns |-> FALSE]
    /\ queue = [c \in Conns |-> << >>]
    /\ tokens = [c \in Conns |-> 0]
    /\ reading = [c \in Conns |-> {}]
    /\ agentHas = [c \in Conns |-> {}]
    /\ regPending = {}
    /\ pathMap = [p \in Paths |-> Absent]
    /\ pathCount = [c \in Conns |-> 0]
    /\ orphaned = {}
    /\ hstate = [s \in Scrapes |-> "idle"]
    /\ target = [s \in Scrapes |-> NoConn]
    /\ tracked = {}
    /\ result = [s \in Scrapes |-> "none"]
    /\ completedBy = [s \in Scrapes |-> NoConn]
    /\ checked = {}
    /\ rsPhase = [c \in Conns |-> "idle"]
    /\ rsOf = [c \in Conns |-> NoConn]
    /\ notices = [c \in Conns |-> {}]
    /\ told = [l \in Launches |-> {}]
    /\ heard = [l \in Launches |-> {}]
    /\ regReclaim = {}

\* Steps the environment may or may not take: connections, registrations, requests, misbehaving agents.
Environment ==
    \/ \E c \in Conns : Connect(c) \/ Disconnect(c)
    \/ \E c \in Conns, p \in Paths : RegisterStart(c, p) \/ Unregister(c, p)
    \/ \E s \in Scrapes : HttpStart(s) \/ HttpTimeout(s)
    \/ \E c \in Conns, s \in Scrapes : EmitCancelled(c, s) \/ Forge(c, s) \/ ForgeCheck(c, s) \/ ForgeApply(c, s)
    \/ StreamLookup(Intruder) \/ StreamClose(Intruder)
    \/ \E b \in Conns : StreamOpen(Intruder, b) \/ StreamCheck(Intruder, b)

\* Steps the system promises to finish once started.
System ==
    \/ \E c \in Conns : SweepPaths(c) \/ FailScrapes(c) \/ Drain(c) \/ DrainEnd(c) \/ Read(c) \/ RemoveOrphan(c)
    \/ \E c \in Conns, p \in Paths : RegisterLocked(c, p) \/ NoticeEmit(c, p) \/ Reclaim(c, p)
    \/ \E s \in Scrapes : HttpTrack(s) \/ HttpEnqueue(s) \/ HttpSend(s) \/ HttpFinish(s)
    \/ \E c \in Conns, s \in Scrapes : Emit(c, s) \/ Respond(c, s)

Next == Environment \/ System

Fairness ==
    /\ \A c \in Conns : WF_vars(SweepPaths(c)) /\ WF_vars(FailScrapes(c)) /\ WF_vars(Drain(c))
                        /\ WF_vars(DrainEnd(c)) /\ WF_vars(Read(c)) /\ WF_vars(RemoveOrphan(c))
    /\ \A c \in Conns, p \in Paths : WF_vars(RegisterLocked(c, p)) /\ WF_vars(NoticeEmit(c, p)) /\ WF_vars(Reclaim(c, p))
    /\ \A s \in Scrapes : WF_vars(HttpTrack(s)) /\ WF_vars(HttpEnqueue(s)) /\ WF_vars(HttpSend(s))
                          /\ WF_vars(HttpFinish(s))
    \* Only a valid connection is sure to send and answer what it reads: an orphan's agent has left it.
    /\ \A c \in Conns, s \in Scrapes : WF_vars(valid[c] /\ Emit(c, s)) /\ WF_vars(valid[c] /\ Respond(c, s))

Spec == Init /\ [][Next]_vars /\ Fairness

-----------------------------------------------------------------------------
(* Properties *)

TypeOK ==
    /\ launch \in [Conns -> Launches]
    /\ phase \in [Conns -> {"unborn", "live", "ctxRemoved", "swept", "gone"}]
    /\ inMgr \subseteq Conns
    /\ valid \in [Conns -> BOOLEAN]
    /\ draining \in [Conns -> BOOLEAN]
    /\ tokens \in [Conns -> Nat]
    /\ reading \in [Conns -> SUBSET Scrapes]
    /\ agentHas \in [Conns -> SUBSET Scrapes]
    /\ regPending \subseteq Conns \X Paths
    /\ pathCount \in [Conns -> Nat]
    /\ orphaned \subseteq Conns
    /\ hstate \in [Scrapes -> {"idle", "picked", "tracked", "enqueued", "awaiting", "done"}]
    /\ target \in [Scrapes -> Conns \cup {NoConn}]
    /\ tracked \subseteq Scrapes
    /\ result \in [Scrapes -> {"none", "agent", "disconnected", "cancelled"}]
    /\ completedBy \in [Scrapes -> Conns \cup {NoConn}]
    /\ checked \subseteq Conns \X Scrapes
    /\ rsPhase \in [Conns -> {"idle", "checked", "open", "notFound"}]
    /\ rsOf \in [Conns -> Conns \cup {NoConn}]
    /\ notices \in [Conns -> SUBSET Paths]
    /\ told \in [Launches -> SUBSET Paths]
    /\ heard \in [Launches -> SUBSET Paths]
    /\ regReclaim \subseteq regPending

\* A non-consolidated path has exactly one agent.
ExclusivePathHasOneAgent ==
    \A p \in Paths : pathMap[p].ctxs # {} /\ ~pathMap[p].consolidated => Cardinality(pathMap[p].ctxs) = 1

\* Every agent on a path is either valid or mid-teardown, about to be swept (finding 7: no path stranded on a dead
\* context that no cleanup removes).
NoStrandedPath ==
    \A p \in Paths : \A c \in pathMap[p].ctxs : valid[c] \/ phase[c] = "ctxRemoved"

\* pathCounts, which decides whether a displaced agent is orphaned, agrees with the path map.
PathCountsAgree ==
    \A c \in Conns : pathCount[c] = Cardinality({p \in Paths : c \in pathMap[p].ctxs})

\* One identity can neither take over nor join a path another identity's live agent serves.
IdentityIsolation ==
    \A p \in Paths : \A c \in pathMap[p].ctxs : valid[c] => ident[c] = pathMap[p].identity

\* Only the agent a scrape was sent to can answer it.
AnswerFromOwner ==
    \A s \in Scrapes : completedBy[s] # NoConn => completedBy[s] = target[s]

\* A path holds at most one live connection of each agent: a reconnect takes its stale connection's place, so a
\* scrape is never sent to a connection its agent has left.
OneConnectionPerLaunch ==
    \A p \in Paths : \A x, y \in pathMap[p].ctxs : x # y /\ valid[x] /\ valid[y] => launch[x] # launch[y]

\* A path serves the labels of its own identity's agents: never those of an agent of another identity that is gone,
\* which a consolidated registration kept when it joined the gone agent rather than taking it off the path.
LabelsOfPathIdentity ==
    \A p \in Paths : pathMap[p].ctxs # {} => pathMap[p].labels = pathMap[p].identity

\* A consolidated agent never shares a path with a non-consolidated one.
ModesNeverMix ==
    \A p \in Paths : \A c \in pathMap[p].ctxs : consol[c] = pathMap[p].consolidated

\* An invalidated connection holds no unread notices, whether it was removed or orphaned: invalidate() clears them and
\* ends the notices stream, and queuePathNotice refuses a notice once the context is invalid, so no notice reaches an
\* agent through a connection the proxy has given up on.
InvalidatedHasNoNotices ==
    \A c \in Conns : ~valid[c] => notices[c] = {}

\* With the transport filter disabled, a stream reads, and as it ends removes, only a context of its caller's identity,
\* even when it named the agentId before that context was registered: no stream that is open, or whose finally is
\* pending, names a registered context of another identity (November #14).
StreamIdentity ==
    \A a \in Conns : rsPhase[a] \in {"open", "notFound"} /\ rsOf[a] \in inMgr => ident[rsOf[a]] = ident[a]

\* A registration that takes path p for connection c, with the agent of another launch it displaces still live.
TakesFromLiveOtherLaunch(c, p) ==
    /\ <<c, p>> \in regPending
    /\ <<c, p>> \notin regPending'
    /\ c \notin pathMap[p].ctxs
    /\ c \in pathMap'[p].ctxs
    /\ \E o \in pathMap[p].ctxs : o # c /\ valid[o] /\ launch[o] # launch[c]

\* A reclaim never takes a path from a live agent of another launch: a displaced agent waits for the path rather than
\* taking it back, which is what kept two agents with the same exclusive path from swapping it every few seconds.
ReclaimNeverDisplaces ==
    [][\A c \in Conns, p \in Paths : <<c, p>> \in regReclaim => ~TakesFromLiveOtherLaunch(c, p)]_vars

\* A registration that takes path p for connection c from a live connection of c's launch opened after it.
TakesFromNewer(c, p) ==
    /\ <<c, p>> \in regPending
    /\ <<c, p>> \notin regPending'
    /\ c \in pathMap'[p].ctxs
    /\ \E o \in pathMap[p].ctxs : valid[o] /\ launch[o] = launch[c] /\ Older(c, o) /\ o \notin pathMap'[p].ctxs

\* A registration from a connection an agent has left, sent before it left it, never takes a path from the agent's
\* newer live connection, which serves it: the path would go to a connection that never answers, and the newer one,
\* left with no paths, would be orphaned as a stale copy of the older.
NewerKeepsPath ==
    [][\A c \in Conns, p \in Paths : ~TakesFromNewer(c, p)]_vars

\* An agent told its path was taken over takes it back once no agent holds it, on whichever connection it has then,
\* unless another agent takes it first or that connection is invalidated: no path is left unserved while an agent told
\* it was taken over is connected. A stale connection of the agent's, invalidated when its own newer one displaced it,
\* is one the agent no longer uses, though the proxy has yet to remove it.
DisplacedReclaims ==
    \A c \in Conns, p \in Paths :
        (p \in told[launch[c]] /\ pathMap[p].ctxs = {}) ~> (c \in pathMap[p].ctxs \/ pathMap[p].ctxs # {} \/ ~valid[c])

\* A registration an agent starts for a path it was told another agent took over is a reclaim, after a reconnect too,
\* so with ReclaimNeverDisplaces a reconnect never takes the path from the live agent holding it.
ReconnectReclaims ==
    [][\A c \in Conns, p \in Paths :
         (<<c, p>> \notin regPending /\ <<c, p>> \in regPending' /\ p \in heard[launch[c]]) => <<c, p>> \in regReclaim']_vars

\* With the timeout disabled, every started scrape still finishes: nothing waits on a request that nobody will
\* answer or fail.
EveryScrapeFinishes ==
    \A s \in Scrapes : (hstate[s] # "idle") ~> (hstate[s] = "done")

=============================================================================
