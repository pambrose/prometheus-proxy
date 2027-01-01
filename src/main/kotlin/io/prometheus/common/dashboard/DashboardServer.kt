package io.prometheus.common.dashboard

import com.google.common.net.HostAndPort
import com.google.common.net.InetAddresses
import com.pambrose.common.util.runCatchingCancellable
import com.pambrose.common.util.simpleClassName
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.github.oshai.kotlinlogging.Level
import io.ktor.http.CacheControl
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.content.CachingOptions
import io.ktor.http.encodeURLParameter
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.html.respondHtml
import io.ktor.server.plugins.cachingheaders.CachingHeaders
import io.ktor.server.request.ApplicationRequest
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.util.AttributeKey
import io.ktor.websocket.ChannelOverflow
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.prometheus.BuildConfig
import io.prometheus.common.AgentValues
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.BaseOptions.Companion.HTTPS_PREFIX
import io.prometheus.common.KeyedThrottles
import io.prometheus.common.runCatchingNonFatal
import io.prometheus.common.warnThrottled
import io.prometheus.common.dashboard.LoginHtml.renderLogin
import io.prometheus.common.dashboard.StaticAsset.Companion.respondAsset
import io.prometheus.proxy.ProxyHttpConfig.configureKtorServer
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.fetchAndUpdate
import kotlin.concurrent.atomics.minusAssign
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

/**
 * What one dashboard is configured with.
 *
 * @param role the process the dashboard belongs to, `proxy` or `agent`: it names the session cookie and the config keys
 *   a log line points to (`<role>.dashboard.allowedOrigins`)
 * @param path the base path, normalized here once (see [DashboardServer.routeBase])
 * @param framing which pages may show the dashboard in a frame, from `<role>.dashboard.framingEnabled` ([Framing.of]):
 *   [Framing.ANY] adds no framing header, [Framing.SAME_ORIGIN] lets only the dashboard's own origin frame it, as the
 *   proxy's `/screens` page does, and [Framing.NONE] refuses framing on every response
 * @param login the login every request must carry once a password is set; null leaves the dashboard open
 * @param loginHeading the login page's heading, the dashboard's name
 * @param icons the brand marks served under [DashboardServer.ICON_DIR], by file name, with their classpath resources
 * @param trustedProxies the reverse proxies whose `X-Forwarded-For` names a client, from
 *   `<role>.dashboard.trustedProxies` (see [DashboardServer.clientAddress])
 */
internal class DashboardSettings(
  val role: String,
  val host: String,
  val port: Int,
  val path: String,
  val refreshInterval: Duration,
  val maxSessions: Int,
  val allowedOrigins: List<String>,
  val allowedHosts: List<String>,
  val framing: Framing,
  val login: DashboardLogin?,
  val loginHeading: String,
  val icons: Map<String, String> = emptyMap(),
  val trustedProxies: TrustedProxies = TrustedProxies.NONE,
)

/**
 * How a dashboard login went, which the server tells its owner of (`onLogin`), for it to count in its
 * `proxy_dashboard_logins_total` or `agent_dashboard_logins_total`.
 */
internal enum class DashboardLoginOutcome {
  /**
   * A right login on the login page, which starts a session. A script's right Basic Auth isn't one: it logs in on every
   * request.
   */
  SUCCESS,

  /** A wrong login, from the login page or a script's Basic Auth. */
  FAILURE,

  /** A login refused unchecked, its address over the limit on wrong ones. */
  BLOCKED,
}

/**
 * Why a dashboard refused a request it was sent, which the server tells its owner of (`onRefusal`), for it to count in
 * its `proxy_dashboard_refusals_total` or `agent_dashboard_refusals_total`.
 */
internal enum class DashboardRefusal {
  /** A page, action, or login from an Origin that isn't the dashboard's own or one of its `allowedOrigins`. */
  ORIGIN,

  /** A request for a Host that isn't one of the dashboard's `allowedHosts`. */
  HOST,
}

/**
 * A pushed frame's HTML, and what the site keeps of it for the next push to compare with, an [M], or null when it keeps
 * nothing (see [DashboardSite.frame]).
 */
internal class DashboardFrame<M : Any>(
  val text: String,
  val sent: M? = null,
)

/**
 * The part of a dashboard that is its own, which [DashboardServer] serves: what it collects, what it shows, and what it
 * does. [V] is what a page's browser says it shows, [S] the snapshot every page renders from, and [M] what a frame
 * pushed to a page keeps for the next push to it to compare with ([DashboardFrame.sent]).
 */
internal interface DashboardSite<V : Any, S : Any, M : Any> {
  /**
   * The changes that retire the cached snapshot and push to every page at once, rather than at the next tick. Read
   * once, as the server starts.
   */
  val changes: Flow<Any?>

  /** Collects a snapshot. The server calls it off the CIO event loop, and caches what it returns ([SnapshotCache]). */
  suspend fun collect(): S

  /**
   * The paths of the site's pages outside [DashboardServer.routeBase], such as the proxy's `/screens`, to which a login
   * may return as to the dashboard's own (see [DashboardServer.safeNext]). Empty for a site with none.
   */
  val outsidePages: Set<String>

  /**
   * Where the bare root sends a browser, unless the dashboard is mounted there: one of [outsidePages], such as the
   * proxy's `/screens`, or null for the dashboard's base path. A login with no page to return to, as from the login
   * page Log out leaves a browser on, goes there too (see [DashboardServer.safeNext]).
   */
  val home: String?

  /**
   * The site's pages and actions, under [DashboardServer.routeBase] but for [outsidePages]. Each action installs its
   * `pageGuard`.
   */
  fun Route.pages(server: DashboardServer<V, S, M>)

  /**
   * The site's WebSocket routes beside the base's `<base>/events`, as full paths, with any `{parameters}`, such as the
   * proxy's `<base>/agent-dashboard/{launch}/events`. Each is served as the base's is: behind
   * [DashboardServer.pageGuard], its sockets counted against `maxSessions`, and checked against their login, and pushed
   * to, by the push loop. Read once, as the server starts; empty for a site with none.
   */
  val eventPaths: List<String>

  /**
   * The paths whose login check doesn't count as a request (see [DashboardSessions.isValid]), such as the screens
   * page's poll of its agent list, so a page left open doesn't keep its login from going idle. Empty for a site with
   * none.
   */
  val quietPaths: Set<String>

  /**
   * What a page on a socket of the route whose [parameters] are given, its path's, never its query's, shows before its
   * first message says, or null for nothing yet. Never throws: the parameters are the browser's.
   */
  fun initialView(parameters: Parameters): V?

  /**
   * What a browser's [message] on a page's WebSocket, of the route whose [parameters] are given, says the page shows.
   * Never throws: both are untrusted.
   */
  fun parseView(
    message: String,
    parameters: Parameters,
  ): V

  /**
   * [view] without the count of messages its page has sent, for a site whose views carry one to stamp their frames
   * with: a message that changes the count alone changes nothing a frame draws, so the server records it, for the next
   * frame's stamp, and pushes nothing for it. Pushing for it let a page stepping its count in a loop have the process
   * render its whole frame once a push interval. A site whose views carry no count returns the view itself. Abstract,
   * as a default would leave the interface a `DefaultImpls` copy of it that nothing calls.
   */
  fun unstamped(view: V): Any

  /**
   * The changes that push to some pages only: each value picks the pages whose view it matches, which are sent a frame
   * from the recent snapshot, without collecting one unless none is usable, and without waking the push loop. The first
   * pushes at once, and a burst's rest are gathered at most once a `DashboardServer.CHANGE_PUSH_INTERVAL`, equal values
   * once, each page any picks pushed once; so a value that picks the same pages as another should equal it, as a data
   * class does. Read once, as the server starts. A predicate that throws costs only itself, and is logged.
   *
   * The server collects it on one coroutine, which renders and queues each batch's frames before it takes the next, so
   * the site must never wait on it: it emits with `tryEmit` into a flow with a buffer, never with a suspending `emit`,
   * which would hold the emitter, as the relay's stream, for as long as the pushes take. A change a full buffer drops
   * reaches its pages at the push loop's next tick.
   */
  val targetedChanges: Flow<(V) -> Boolean>

  /**
   * Told every open page's view, null for a page that hasn't said, after sockets open, close, or change what their
   * pages show, or the server ends a session: a burst is told at once, then at most once a short interval, the latest
   * last. Called on a coroutine of the server's own, one call at a time, and never under a lock of the server's. A call
   * that throws is logged, and the next change is told as any other.
   */
  fun viewsChanged(views: List<V?>)

  /**
   * The frame to push to a page showing [view], or showing nothing yet when it is null, from [snapshot]. [sent] is what
   * the last frame sent to the page kept, or null when none was.
   */
  fun frame(
    snapshot: S,
    view: V?,
    sent: M?,
    routeBase: String,
  ): DashboardFrame<M>
}

/**
 * One dashboard's web server, on its own port: a Ktor CIO server serving a [DashboardSite]'s pages, with what every
 * dashboard shares.
 *
 * - **Exposure.** With a password set, every request needs a session from the login page ([LoginHtml]), or, from a
 *   script, the login as HTTP Basic Auth (see [DashboardLogin] and [DashboardSessions]). Without either, before
 *   routing, a page request is sent to the login page and anything else gets a 401. Without a password, the port has no
 *   authentication. Either way, what the server can bound, it does: a foreign browser origin is refused on the
 *   WebSocket and every action ([pageGuard]), sessions are capped, a session that stops reading is closed rather than
 *   buffered for, a page request or a browser message renders the recent snapshot rather than collecting one (see
 *   [SnapshotCache]), and a browser's messages push to its page at most once an interval, and only as they change
 *   what it shows. A non-empty `allowedHosts` also refuses a request naming an unknown host, which stops DNS rebinding;
 *   without a login, the options make it this machine's own names when none are listed ([defaultAllowedHosts]).
 *   Every response refuses a script but the dashboard's own and leaks no URL to another site ([SecurityHeaders]),
 *   with `framingEnabled` false, no response may be framed by another page, and with a password set, none but the
 *   versioned assets may be kept in a browser's cache. The root's redirect to the site's [DashboardSite.home] and a
 *   HEAD asking whether the dashboard is up need no login. A refused Origin or Host, which needs no login, is logged
 *   cut and escaped, at INFO at most once a minute for each address and twenty a minute in all. A client's address is
 *   its TCP peer's, or, from a reverse proxy listed in `trustedProxies`, the one its `X-Forwarded-For` gives (see
 *   [clientAddress]). Past the limit on wrong logins, only an address that logged in rightly of late may log in
 *   ([LoginLimiter]), and each login and Log out is logged at INFO with its address.
 * - **Assets.** htmx and its WebSocket extension, the dashboards' own scripts, and the site's brand marks, from the
 *   classpath, under URLs that carry a version of their content, so a year-long cache, which a reload doesn't
 *   revalidate (`immutable`), can never run an old script against new markup. Each is read and gzipped once, never
 *   per request, and a client that allows gzip gets it gzipped (see [StaticAsset]).
 * - **Updates.** One shared push loop, not one per session. It wakes on one of the site's [DashboardSite.changes] or a
 *   timer tick, collects a single snapshot, and fans a frame out to every connected session. The tick is what keeps
 *   drifting values live: without it, an idle process would freeze its countdowns until the next change. Nothing in
 *   the loop waits on a browser, so no one client can hold up the others' pushes: a session is closed on a coroutine of
 *   its own, and one whose send fails, as once its outgoing buffer is full, is dropped then. A collect that throws is
 *   logged, and the loop carries on at its next wake or tick. A frame the site leaves empty, with nothing new for its
 *   page, is sent to no one.
 * - **A second kind of page.** A site's [DashboardSite.eventPaths], such as the proxy's agent pages', are WebSockets
 *   beside the base's, whose sessions share its set, cap, login checks, and push loop; each page shows the site's
 *   initial view of its route until it says, and its messages are read with its route's parameters. A site's
 *   [DashboardSite.targetedChanges], such as an agent's update, push to the pages they match, and to no other, the
 *   first at once and a burst's rest gathered at most once a [CHANGE_PUSH_INTERVAL], each page pushed once for them,
 *   and the site is told every open page's view as they change ([DashboardSite.viewsChanged]), to do only the work a
 *   page watches.
 */
internal class DashboardServer<V : Any, S : Any, M : Any>(
  val settings: DashboardSettings,
  private val site: DashboardSite<V, S, M>,
  // The login page's sessions. A spec passes its own, with a time source it moves, to end one without waiting.
  private val logins: DashboardSessions = DashboardSessions(),
  // How often a page's socket is pinged, and how long its browser has to answer. A spec passes a short one.
  private val pingInterval: Duration = PING_INTERVAL,
  // Told of each request refused for its Origin or Host, for the owner's metrics.
  private val onRefusal: (DashboardRefusal) -> Unit = {},
  // Told how each login went, for the owner's metrics; see DashboardLoginOutcome for what counts as one.
  private val onLogin: (DashboardLoginOutcome) -> Unit = {},
) {
  /** The base path, with a leading slash; `/` at a root mount. */
  val basePath = "/" + settings.path.trim('/')

  /**
   * The base with no trailing slash, so every sub-route joins with a single separator. Empty at a root mount, where
   * plain interpolation of [basePath] would yield "//events" -- which a browser reads as a protocol-relative URL and
   * resolves to a host named "events". Normalized here, once: the routes registered and the links the site renders are
   * the same URLs, so a rule applied in only one of the two layers is a rule that can disagree with itself.
   */
  val routeBase = basePath.trimEnd('/')

  /** Whether a login is required. */
  val loginEnabled = settings.login != null

  /**
   * The address of [request]'s client, which the limit on wrong logins and the throttle on refused Origin and Host
   * notices count by, the log's lines for a login, a wrong one, a Log out, and a page past `maxSessions` name, and the
   * site's Scrape now records and logs: the TCP peer's, or, when the peer is a reverse proxy listed in
   * `trustedProxies`, the client its `X-Forwarded-For` names (see [TrustedProxies]). Every one of them reads it here,
   * so they can't disagree.
   */
  fun clientAddress(request: ApplicationRequest): String = settings.trustedProxies.clientAddress(request)

  /** One connected browser: how to reach it, and what its page shows. */
  private class Session<V : Any, M : Any>(
    // The login session the page's socket was let in with, which the push loop ends it with; null without a login, or
    // for a script's socket, which logs in with Basic Auth on every request rather than keeping a session.
    val login: String?,
    // The frames waiting for the browser, which a push queues without waiting on it, and the socket's writer takes.
    val outbox: SessionOutbox,
    // Closes the socket, with a close frame when given a reason, and drops its connection when not, or when the
    // browser doesn't take the frame in time (see closer). Can wait that long, so called only through end().
    val close: suspend (CloseReason?) -> Unit,
    // What the page shows until its browser says: the site's initial view of the socket's route (see
    // DashboardSite.initialView), null for the base's.
    initialView: V?,
  ) {
    // Written by this session's socket coroutine and read by the shared push loop, hence @Volatile. The initial view
    // until the browser's first message says which page it shows. The browser sends that message as soon as the socket
    // opens.
    @Volatile
    var view: V? = initialView

    // Whether this session's last push failed to render, so a run of failures is logged at ERROR once rather than every
    // refresh.
    @Volatile
    var renderFailed = false

    // Held for the whole of a push to this session, from reading its view to recording what was sent. The push loop
    // and the session's own coroutines both push, and without it the two could record in one order and send in
    // the other, leaving [sent] naming a frame the page never got.
    val pushing = Mutex()

    // What the last frame sent to this page kept for the next to compare with (DashboardFrame.sent). Guarded by
    // pushing.
    var sent: M? = null

    // Answers a page that asks whether its socket still works (checkQuiet in dashboard.js) with a message that holds
    // nothing, which the page drops, having heard from its socket. Not behind two frames that wait for it, which will
    // say as much, so a page that asks in a loop can't fill its outbox. One may be a frame the page has just had.
    suspend fun answer() =
      pushing.withLock {
        if (outbox.waiting < 2) outbox.offer(BLANK)
      }
  }

  private val sessions = ConcurrentHashMap.newKeySet<Session<V, M>>()
  private val wake = Channel<Unit>(Channel.CONFLATED)

  // Sent as a socket opens or closes, or its page's view changes, for the site to be told every open page's view (see
  // start). Conflated, and read by one coroutine, which reads the views when it tells, so the site is told one call at
  // a time, outside every lock, and its last call has the views as they are, never a list an earlier call overtook.
  private val viewChanges = Channel<Unit>(Channel.CONFLATED)

  // The push loop's, the change watch's, and each closing socket's. A failure in one is logged through the logger,
  // rather than printed to stderr by the default handler, outside the process's log.
  private val scope =
    CoroutineScope(
      SupervisorJob() + Dispatchers.IO +
        CoroutineExceptionHandler { _, e -> logger.error(e) { "A ${settings.role} dashboard task failed" } },
    )

  // The push loop's collects, the targeted watch's predicates, and the site's telling of views: each run of failures is
  // logged at ERROR once, and the rest of it at DEBUG. Each is its own coroutine's alone.
  private val collectFailures =
    FailureRun(
      "Failed to collect the ${settings.role} dashboard's snapshot; trying again at its next change or tick",
      "Dashboard snapshot not collected again",
    )
  private val matchFailures =
    FailureRun(
      "Failed to match a targeted ${settings.role} dashboard change to its pages; pushing the next",
      "Targeted dashboard change not matched again",
    )
  private val viewsFailures =
    FailureRun(
      "Failed to tell the site the ${settings.role} dashboard's pages' views; telling it at the next change",
      "Dashboard pages' views not told again",
    )

  // A run of one kind of failure, for its log: the first at ERROR, with its stack, and the rest at DEBUG, until a
  // success ends the run, so a failure at every tick or change is logged once rather than each time.
  private class FailureRun(
    private val first: String,
    private val again: String,
  ) {
    private var failing = false

    fun succeeded() {
      failing = false
    }

    fun failed(e: Throwable) {
      if (failing)
        logger.debug { "$again: ${e.simpleClassName}" }
      else
        logger.error(e) { first }
      failing = true
    }
  }

  // Normalized once. Null when allowedHosts is empty, which turns the Host check off.
  private val hostAllowlist: Set<String>? = hostAllowlist(settings.allowedHosts, settings.allowedOrigins)

  // Claimed before a session joins [sessions] and released after it leaves, so the cap holds under concurrent
  // connects; the set's own size is only an estimate while another thread is adding to it.
  private val sessionCount = AtomicInt(0)

  /**
   * What every page and session renders from; the push loop refills it on each wake.
   *
   * Collected off the CIO event loop: the state a site reads may be guarded with `synchronized` (the proxy's path map
   * is), and Kotlin's `synchronized` parks the carrier thread rather than suspending the coroutine, which would couple
   * the dashboard to the process's own work, and the work to the dashboard.
   */
  val snapshots = SnapshotCache(settings.refreshInterval) { withContext(Dispatchers.IO) { site.collect() } }

  /**
   * The guard on every route the page's script calls, the WebSocket and the actions, so a page on another site can't
   * use one through a viewer's browser. It refuses a foreign Origin (see [isOriginAllowed]). An action, any request but
   * a GET (the WebSocket handshake is one), must also carry the header htmx and the page's script send, which another
   * site's page can't add without a CORS preflight the dashboard never answers; the origin check alone lets through a
   * request with no Origin. Runs before the WebSocket upgrade, so a refused page never receives a frame.
   */
  val pageGuard = guard("DashboardPageGuard", ::pageRefusal)

  // The login and logout forms' guard, which the browser posts itself and so sends no HX-Request header: the Origin
  // check alone.
  private val originGuard = guard("DashboardOriginGuard", ::originRefusal)

  // Refuses a page's socket with a 503 before it opens, while as many are open as the limit allows, so the page counts
  // itself disconnected and waits between its tries. Closed once open, as it was, each try counted as a connection: the
  // page went between live and reconnecting twice a second. Installed after pageGuard, whose refusal stands. Two pages
  // can find the last place free at once, so the socket's handler claims it (reserveSession), and closes the one that
  // came second, which is refused here when it tries again.
  private val roomGuard =
    createRouteScopedPlugin("DashboardRoomGuard") {
      onCall { call ->
        if (!call.response.isCommitted && sessionCount.load() >= settings.maxSessions) {
          val address = clientAddress(call.request)
          logger.warnThrottled(warnings[Warning.NO_ROOM], address) {
            "Refused a dashboard page from $address: ${settings.maxSessions} are open, the most " +
              "${settings.role}.dashboard.maxSessions allows"
          }
          call.respondText(NO_ROOM, ContentType.Text.Plain, HttpStatusCode.ServiceUnavailable)
        }
      }
    }

  // A route-scoped plugin answering a 403 with whatever [refusal] gives a request, which proceeds when it gives null.
  private fun guard(
    name: String,
    refusal: (ApplicationRequest) -> String?,
  ) = createRouteScopedPlugin(name) {
    onCall { call ->
      refusal(call.request)?.also { call.respondText(it, ContentType.Text.Plain, HttpStatusCode.Forbidden) }
    }
  }

  // Why pageGuard refuses [request], or null when it may proceed.
  private fun pageRefusal(request: ApplicationRequest): String? {
    val notThePage = request.httpMethod != HttpMethod.Get && request.headers[HX_REQUEST_HEADER] != "true"
    return originRefusal(request) ?: "Only the dashboard's page may ask for this".takeIf { notThePage }
  }

  // Why a request from [request]'s Origin is refused, or null when it may proceed (see isOriginAllowed).
  private fun originRefusal(request: ApplicationRequest): String? {
    val origin = request.headers[HttpHeaders.Origin]
    if (isOriginAllowed(origin, request.headers[HttpHeaders.Host], settings.allowedOrigins))
      return null
    refused(DashboardRefusal.ORIGIN, clientAddress(request)) {
      "Refused a dashboard request from origin ${shownHeader(origin)}; " +
        "add it to ${settings.role}.dashboard.allowedOrigins if expected"
    }
    return "Origin not allowed"
  }

  // Which addresses' refused Origins, and which addresses' refused Hosts, may be logged at INFO now: a throttle for
  // each kind, by address.
  private val refusalNotices = KeyedThrottles(DashboardRefusal::class)

  // A request from [address] refused for its Origin or Host, which needs no login: counted (onRefusal), and logged at
  // INFO at most once a minute for each address and kind, and twenty a minute in all for each kind, and at DEBUG
  // otherwise, so a client refused in a loop, from one address or many, can't flood the log, and with the header cut
  // and escaped (shownHeader), so it can't write control characters or a request line's worth into it.
  private fun refused(
    refusal: DashboardRefusal,
    address: String,
    message: () -> String,
  ) {
    onRefusal(refusal)
    logger.warnThrottled(refusalNotices[refusal], address, Level.INFO, message)
  }

  // The cookie that carries a login page's session: named for the role and the port, since a browser sends a host's
  // cookies to every port on it, and an HA pair can run on one host.
  private val sessionCookie = cookieName(settings.role, settings.port)
  private val loginPath = "$routeBase/login"
  private val logoutPath = "$routeBase/logout"

  // The lines a client can repeat at will, each logged at WARN at most once a minute for its key and twenty a minute in
  // all, and at DEBUG otherwise.
  private enum class Warning {
    /** A wrong login, by its client's address. */
    BAD_LOGIN,

    /** A page refused while as many are open as `maxSessions` allows, by its client's address. */
    NO_ROOM,
  }

  private val warnings = KeyedThrottles(Warning::class)

  // The limit on wrong logins, which refuses every login from an address past it, or from any but those that logged in
  // rightly of late past the overall one, before its password is looked at, from the form or as Basic Auth.
  private val limiter = LoginLimiter(MAX_BAD_LOGINS_PER_ADDRESS, MAX_BAD_LOGINS_OVERALL)

  // Application-wide, like hostCheck, and installed after it, so it runs before routing and covers every page, asset,
  // and action, the WebSocket handshake, and a path that would 404: a route added later can't miss it. Installed only
  // with a password set. Lets through a valid session, or a script's right Basic login; sends a page request to the
  // login page and answers anything else with a 401. Never with WWW-Authenticate, which would have a browser show its
  // own prompt. The login and logout routes need no session. Basic Auth is for scripts only (see isBrowser).
  private fun authCheck(login: DashboardLogin) =
    createApplicationPlugin("DashboardAuthCheck") { onCall { checkLogin(it, login) } }

  private suspend fun checkLogin(
    call: ApplicationCall,
    login: DashboardLogin,
  ) {
    if (needsNoLogin(call.request))
      return
    // A browser must use the login page: one that once saved a Basic login sends it with every request, which would
    // skip the page and outlast Log out. So a browser's Basic login is ignored, and only a script's is read: one with
    // none of the headers a browser sends (see isBrowser).
    val header = if (isBrowser(call.request)) null else call.request.headers[HttpHeaders.Authorization]
    if (header == null || !basicLoginAnswered(call, header, login))
      refuseWithoutLogin(call)
  }

  // Whether [request] may proceed without a login: one for the login or logout route, a liveness check, the root's
  // redirect, or with a valid session.
  private fun needsNoLogin(request: ApplicationRequest): Boolean {
    val path = request.path()
    if (path == loginPath || path == logoutPath)
      return true
    if (isLivenessCheck(request) || isRootRedirect(request))
      return true
    // A quiet path's check, as the screens page's poll, is no request of the reader's, so a page left open doesn't keep
    // its login from going idle.
    val token = request.cookies[sessionCookie]
    val valid = logins.isValid(token, counts = path !in site.quietPaths)
    // The session that let the request in, which a page's socket is ended with (Session.login); never a cookie that
    // came with a script's Basic login and let nothing in.
    if (valid && token != null)
      request.call.attributes.put(ACCEPTED_LOGIN, token)
    return valid
  }

  // A GET of the bare root while the dashboard isn't mounted there, which only redirects (see rootRedirect), so it
  // needs no login: the page it leads to asks for one, and a login asked for here would return to the dashboard,
  // never to the proxy's /screens, the root's home while screens are listed.
  private fun isRootRedirect(request: ApplicationRequest) =
    routeBase.isNotEmpty() && request.httpMethod == HttpMethod.Get && request.path() == "/"

  // A HEAD of the base path or of /session, which the proxy's screens page sends every few seconds to see whether a
  // dashboard answers, as a dashboard's page does that has heard nothing for a while (dashboard.js). It says only that
  // the dashboard is up, as the login page does to anyone, so it needs no login, and the routes answer it with a 204,
  // where it was a 405, or a 401 with a login set, in every log that counts them.
  private fun isLivenessCheck(request: ApplicationRequest) =
    request.httpMethod == HttpMethod.Head && request.path() in livenessPaths

  private val livenessPaths: Set<String> = [basePath, "$routeBase/$SESSION_SEGMENT"]

  // A script's Basic login, [header]: true when it is let in, or refused for the limit on wrong logins, which answers
  // it here; false when it is wrong, which counts against the limit and is answered as no login is.
  private suspend fun basicLoginAnswered(
    call: ApplicationCall,
    header: String,
    login: DashboardLogin,
  ): Boolean {
    val address = clientAddress(call.request)
    if (limiter.isBlocked(address)) {
      onLogin(DashboardLoginOutcome.BLOCKED)
      call.response.header(HttpHeaders.RetryAfter, RETRY_AFTER_SECS)
      call.respondText(LoginHtml.LIMITED, ContentType.Text.Plain, HttpStatusCode.TooManyRequests)
      return true
    }
    if (login.accepts(header)) {
      // Not logged, nor counted as a login (DashboardLoginOutcome.SUCCESS): a script's Basic login comes with every
      // request it makes.
      limiter.recordSuccess(address)
      return true
    }
    recordBadLogin(address)
    return false
  }

  // A request without a login: a page request goes to the login page, and anything else gets a 401.
  private suspend fun refuseWithoutLogin(call: ApplicationCall) {
    if (wantsPage(call.request))
      call.seeOther("$loginPath?${LoginHtml.NEXT_FIELD}=${call.request.uri.encodeURLParameter()}")
    else
      call.respondText("Login required", ContentType.Text.Plain, HttpStatusCode.Unauthorized)
  }

  // The login page, for a page asked for without a session or after a wrong login. Like every response with a login
  // set, never cached, and like every response, never framed while framingEnabled is false (see SecurityHeaders and
  // caching).
  private suspend fun ApplicationCall.respondLogin(
    next: String,
    username: String = "",
    alert: String? = null,
    status: HttpStatusCode = HttpStatusCode.OK,
  ) = respondHtml(status) { renderLogin(LoginHtml.Form(settings.loginHeading, routeBase, next, username, alert)) }

  // The login form's POST, behind originGuard: a body over MAX_LOGIN_BODY_BYTES (or of unknown length) refused unread,
  // any login from an address past the limit on wrong ones refused, and a right one given a session and sent on to
  // next.
  private suspend fun ApplicationCall.logIn(login: DashboardLogin) {
    val length = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (length == null || length > MAX_LOGIN_BODY_BYTES)
      return respondText("Login form too large", ContentType.Text.Plain, HttpStatusCode.PayloadTooLarge)
    val form = runCatchingCancellable { receiveParameters() }.getOrDefault(Parameters.Empty)
    val username = form[LoginHtml.USERNAME_FIELD].orEmpty().take(LoginHtml.MAX_FIELD_LENGTH)
    val next = safeNext(form[LoginHtml.NEXT_FIELD], routeBase, site.outsidePages, site.home)
    val address = clientAddress(request)
    if (limiter.isBlocked(address)) {
      onLogin(DashboardLoginOutcome.BLOCKED)
      response.header(HttpHeaders.RetryAfter, RETRY_AFTER_SECS)
      respondLogin(next, username, LoginHtml.LIMITED, HttpStatusCode.TooManyRequests)
    } else if (login.accepts(username, form[LoginHtml.PASSWORD_FIELD].orEmpty())) {
      // Secure when the browser reached the dashboard over https, as through a TLS-terminating reverse proxy.
      val secure = request.headers[HttpHeaders.Origin]?.startsWith(HTTPS_PREFIX, ignoreCase = true) == true
      setSessionCookie(logins.create(), secure)
      onLogin(DashboardLoginOutcome.SUCCESS)
      limiter.recordSuccess(address)
      logger.info { "Logged in to the ${settings.role} dashboard from $address" }
      seeOther(next)
    } else {
      recordBadLogin(address)
      respondLogin(next, username, LoginHtml.FAILED, HttpStatusCode.Unauthorized)
    }
  }

  // Sets the session cookie to [token], kept for a session's longest life; a null token expires it. At the base path,
  // and at each of the site's pages outside it, as the proxy's /screens, so a browser sends it to them too, with the
  // same token; at a root mount the root covers them. Not at the root otherwise: a browser would send the token to
  // every other app on the host, and after a rollback to a dashboard that reads only the base path's, a root cookie
  // left from this one, dead after the restart, would be the one it read, sending every sign-in back to the login page.
  private fun ApplicationCall.setSessionCookie(
    token: String?,
    secure: Boolean = false,
  ) {
    for (path in cookiePaths) {
      response.header(HttpHeaders.SetCookie, sessionCookieHeader(token, path, secure))
    }
  }

  // Where the session cookie is set: the base path, and each page outside it but at a root mount.
  private val cookiePaths = if (basePath == "/") ["/"] else [basePath] + site.outsidePages

  // The Set-Cookie value for [token] at [path]; a null token expires the cookie there.
  private fun sessionCookieHeader(
    token: String?,
    path: String,
    secure: Boolean,
  ): String {
    val maxAge = if (token == null) 0 else DashboardSessions.MAX_AGE_SECS
    val flags = if (secure) "; Secure" else ""
    return "$sessionCookie=${token.orEmpty()}; Max-Age=$maxAge; Path=$path; HttpOnly; SameSite=Lax$flags"
  }

  // A wrong login, from the form or Basic Auth: counted against the limit, and logged at WARN at most once a minute
  // for each address, and twenty a minute in all, and at DEBUG otherwise, so a client guessing in a loop, from one
  // address or many, can't flood the log, never with the username it gave, which is the client's own text. The one that
  // reaches the limit is logged at WARN too.
  private fun recordBadLogin(address: String) {
    onLogin(DashboardLoginOutcome.FAILURE)
    val limited = limiter.recordFailure(address)
    logger.warnThrottled(warnings[Warning.BAD_LOGIN], address) {
      "Refused a dashboard request from $address with a wrong login"
    }
    if (limited)
      logger.warn {
        "Too many wrong dashboard logins, from $address or in all: refusing them for up to a minute " +
          "($MAX_BAD_LOGINS_PER_ADDRESS from one address, or $MAX_BAD_LOGINS_OVERALL in all, within a minute; " +
          "past the second, but for addresses that logged in rightly within the week)"
      }
  }

  // Application-wide rather than route-scoped, so it runs before routing and covers every page, asset, and the
  // WebSocket. See isHostAllowed.
  private val hostCheck = createApplicationPlugin("DashboardHostCheck") { onCall { checkHost(it) } }

  private suspend fun checkHost(call: ApplicationCall) {
    val host = call.request.headers[HttpHeaders.Host]
    if (!isHostAllowed(host, hostAllowlist)) {
      refused(DashboardRefusal.HOST, clientAddress(call.request)) {
        "Refused a dashboard request for host ${shownHeader(host)}; " +
          "add it to ${settings.role}.dashboard.allowedHosts if expected"
      }
      call.respondText("Host not allowed", ContentType.Text.Plain, HttpStatusCode.Forbidden)
    }
  }

  private val server = buildServer()

  private fun buildServer() =
    embeddedServer(
      factory = CIO,
      configure = {
        connector {
          host = settings.host
          port = settings.port
        }
      },
    ) {
      // Shares the proxy's own Ktor configuration: compression, for the pages (the assets are gzipped once, at load,
      // and keep it off: see StaticAsset.respondAsset), StatusPages so a failure returns a logged 500 rather than a
      // bare one, and the Date header. Request logging is off -- a dashboard polling its own socket would drown the
      // process's logs.
      configureKtorServer(isLoggingEnabled = false)
      install(SecurityHeaders.plugin(settings.framing))
      install(hostCheck)
      settings.login?.also { install(authCheck(it)) }
      install(WebSockets) {
        // Ktor's defaults send no pings and buffer outgoing frames without limit, so a client that stops reading
        // would pile up a frame per push until the process ran out of memory. Pings find a dead peer. A session's
        // frames wait in its own SessionOutbox, bounded by their size, whose writer sends them through a buffer of
        // one, waiting on the browser, so the frames Ktor holds are a few, and a push never waits: one that finds the
        // outbox full drops the session (see push). A ping waiting on a full buffer past its timeout closes it too.
        pingPeriodMillis = pingInterval.inWholeMilliseconds
        timeoutMillis = pingInterval.inWholeMilliseconds
        // A browser message is a few dozen bytes; the default accepts, and buffers whole, a frame of any size.
        maxFrameSize = MAX_INCOMING_FRAME_BYTES
        channels { outgoing = bounded(1, ChannelOverflow.SUSPEND) }
      }
      install(CachingHeaders) {
        // The served asset URLs carry a version of their content (ASSET_DIR and ICON_DIR, htmx's and Simple Icons'
        // versions; DashboardAssets.DIR, a hash of the dashboards' own scripts), so a URL's content never changes and a
        // year-long max-age, immutable, is safe. An unversioned URL would let a browser keep running a cached htmx
        // after an upgrade.
        options { _, outgoing -> caching(outgoing.contentType) }
      }

      routing {
        rootRedirect()
        settings.login?.also { loginRoutes(it) }
        // Whether this request may use the dashboard: the auth check answers first, so this is a 204 only when it may.
        // The page's script asks when its WebSocket closes, so an expired session lands on the login page.
        get("$routeBase/$SESSION_SEGMENT") { call.respond(HttpStatusCode.NoContent) }
        // Whether the dashboard is up, for the screens page's checks, before any login (see isLivenessCheck).
        livenessPaths.forEach { path -> head(path) { call.respond(HttpStatusCode.NoContent) } }
        assetRoutes()
        with(site) { pages(this@DashboardServer) }
        events()
      }
    }

  // The dashboard lives under basePath (default /dashboard), so the bare root would otherwise 404. Send it to the
  // site's home, the proxy's /screens while it lists screens, else the dashboard. Skipped when basePath is already "/"
  // -- there the site's page route owns the root, and a second handler would be a duplicate. Temporary rather than
  // permanent: basePath and the screens are configurable, so a cached 301 would be wrong if either changed. It needs no
  // login (see isRootRedirect).
  private fun Route.rootRedirect() {
    if (routeBase.isNotEmpty())
      get("/") { call.respondRedirect(site.home ?: basePath, permanent = false) }
  }

  // A year, immutable, for what ASSET_DIR, ICON_DIR, and DashboardAssets.DIR serve (see CachingHeaders above). With a
  // login set, no-store for every other response, the login page's included, so a page behind the login isn't kept to
  // be shown again after Log out, as from the browser's back button; without one, nothing.
  private fun caching(contentType: ContentType?): CachingOptions? =
    when {
      CACHED_TYPES.any { contentType?.match(it) == true } -> CachingOptions(ImmutableYear)
      loginEnabled -> CachingOptions(NO_STORE)
      else -> null
    }

  // The login page and its form, and Log out, only with a password set. A browser that already has a session, as one
  // signed in from another tab, goes on to the login page's next, which the page would have sent it to.
  private fun Route.loginRoutes(credentials: DashboardLogin) {
    route(loginPath) {
      install(originGuard)
      get {
        val next = safeNext(call.request.queryParameters[LoginHtml.NEXT_FIELD], routeBase, site.outsidePages, site.home)
        if (logins.isValid(call.request.cookies[sessionCookie]))
          call.seeOther(next)
        else
          call.respondLogin(next)
      }
      post { call.logIn(credentials) }
    }
    route(logoutPath) {
      install(originGuard)
      post {
        if (endLogin(call.request.cookies[sessionCookie]))
          logger.info { "Logged out of the ${settings.role} dashboard from ${clientAddress(call.request)}" }
        call.setSessionCookie(null)
        call.seeOther(loginPath)
      }
    }
  }

  // Ends [token]'s login, and closes its open pages now, rather than at the push loop's next tick, without waking the
  // loop; true when it named a session. Log out needs no login, so anyone can post it in a loop: one naming no session
  // costs a lookup and nothing more, and isn't logged, and a page's token is compared only with a token that named a
  // session, by the client that holds it.
  private fun endLogin(token: String?): Boolean {
    val ended = logins.remove(token)
    if (ended)
      sessions.filter { it.login == token }.forEach { end(it, SESSION_ENDED) }
    return ended
  }

  // Explicit allowlists rather than staticResources, so there is no path-traversal surface and no dependence on how
  // Ktor interprets a basePackage. Each asset is gzipped already, for a client that allows it (respondAsset). Each
  // reads its file from its route, never a query, which call.parameters would give first.
  private fun Route.assetRoutes() {
    get("$routeBase/$ASSET_DIR/{file}") {
      call.respondAsset(htmxAssets[call.pathParameters["file"]], ContentType.Application.JavaScript)
    }

    // The dashboards' own scripts, at their version, the same way (DashboardAssets).
    get("$routeBase/${DashboardAssets.DIR}/{file}") {
      val asset = call.pathParameters["file"]?.let(DashboardAssets::asset)
      call.respondAsset(asset, ContentType.Application.JavaScript.withCharset(Charsets.UTF_8))
    }

    // The site's brand marks, the same way. An SVG is a document that can run script, so one opened directly runs
    // sandboxed, with no access to the dashboard's origin, beside the policy every response carries (SecurityHeaders);
    // as a mask image, a page's only use of one, it changes nothing.
    get("$routeBase/$ICON_DIR/{file}") {
      val asset = iconAssets[call.pathParameters["file"]]
      if (asset != null) call.response.header(SecurityHeaders.CONTENT_SECURITY_POLICY, "sandbox")
      call.respondAsset(asset, ContentType.Image.SVG)
    }
  }

  // The page's WebSocket, at the base and at each of the site's eventPaths: the frame for what it shows at once, and
  // again as its messages change what it shows. Every route's sockets are sessions of the one set, counted against the
  // one cap, and pushed to, and checked against their login, by the one push loop.
  private fun Route.events() {
    for (path in ["$routeBase/events"] + site.eventPaths) {
      route(path) {
        install(pageGuard)
        install(roomGuard)
        webSocket {
          // Read before a slot is claimed, so a site's failure can't leave one claimed.
          val initialView = site.initialView(call.routeParameters)
          // Another page took the last place since roomGuard looked.
          if (!reserveSession()) {
            close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, NO_ROOM))
            return@webSocket
          }
          val session =
            Session<V, M>(
              // The session the login check let the socket in with: none without a login, whose check never runs,
              // nor for a script's Basic login, whose socket the push loop ended at its next tick, every time it
              // reconnected, when it sent a stale cookie too (December 16 review, #62).
              login = call.attributes.getOrNull(ACCEPTED_LOGIN),
              outbox = SessionOutbox(),
              // This handler's own coroutine is the connection's: Ktor runs it in a child of the socket's job.
              close = closer(this, currentCoroutineContext().job),
              initialView = initialView,
            )
          sessions.add(session)
          viewChanges.trySend(Unit)
          try {
            coroutineScope {
              val writer = launch { write(session) }
              // A frame at once, rather than making the browser wait for the first change or tick. The regions that
              // depend on what the page shows follow its first message (see readViews).
              recentOrNull()?.let { push(session, it) }
              readViews(session)
              writer.cancel()
            }
          } catch (e: IOException) {
            // The browser has gone without closing its socket, as a laptop that sleeps does: it answered no ping, or
            // its connection failed. Ktor logs an IOException its handler throws at ERROR, with its stack trace, and a
            // cancellation not at all, and ends the socket for either. Returning instead would leave Ktor's session in
            // memory, waiting for the browser to close its side.
            logger.debug { "Dashboard browser stopped answering, so its session is ended: ${e.simpleClassName}" }
            throw CancellationException("The dashboard's browser stopped answering", e)
          } finally {
            session.outbox.close()
            sessions.remove(session)
            sessionCount -= 1
            viewChanges.trySend(Unit)
          }
        }
      }
    }
  }

  // Writes [session]'s frames to its socket as its browser takes them. A write fails when the browser has gone, and the
  // session is ended then. Only this coroutine's own cancellation, as the socket ends, is passed on: a gone browser's
  // cancelled channel fails a send with a CancellationException too.
  private suspend fun DefaultWebSocketServerSession.write(session: Session<V, M>) {
    runCatching { session.outbox.drain { text -> outgoing.send(Frame.Text(text)) } }
      .onFailure {
        currentCoroutineContext().ensureActive()
        logger.debug { "Dashboard frame not written, so its session is ended: ${it.simpleClassName}" }
        end(session, reason = null)
      }
  }

  // A socket route's own parameters, such as the proxy's agent pages' launch, never its query's, which Ktor's
  // call.parameters puts ahead of them: a socket's URL can't name another agent with a query, nor make the base's
  // socket an agent page's. A routed call is always a RoutingCall; anything else gets none, failing closed, rather
  // than call.parameters, where the query would win again.
  private val ApplicationCall.routeParameters: Parameters
    get() = (this as? RoutingCall)?.pathParameters ?: Parameters.Empty

  // Reads what [session]'s page shows from its messages, and pushes it a frame for each change: the first at once, and
  // the rest of a burst at most once a VIEW_PUSH_INTERVAL, the latest last. A message is a few bytes, and its frame can
  // be the page's whole table, so a push for every message would let a client sending them in a loop have the process
  // render as fast as it sends; a message that changes nothing pushes nothing, nor does one that changes only the
  // page's message count (DashboardSite.unstamped), which the next push stamps. The view is recorded as it comes, so a
  // push from the loop in between renders it too. The same message again is a page's that has heard nothing for a
  // while, asking whether its socket still works, and is answered.
  private suspend fun DefaultWebSocketServerSession.readViews(session: Session<V, M>) =
    coroutineScope {
      // The socket route's, which the site reads a message with, as the proxy's agent pages name their agent.
      val parameters = call.routeParameters
      val changed = Channel<Unit>(Channel.CONFLATED)
      val pusher =
        launch {
          changed.receiveAsFlow().spaced(VIEW_PUSH_INTERVAL).collect { recentOrNull()?.let { push(session, it) } }
        }
      try {
        for (frame in incoming) {
          val view = (frame as? Frame.Text)?.let { site.parseView(it.readText(), parameters) } ?: continue
          val redraws = session.view?.let(site::unstamped) != site.unstamped(view)
          if (view == session.view) session.answer()
          session.view = view
          if (redraws) {
            viewChanges.trySend(Unit)
            changed.trySend(Unit)
          }
        }
      } finally {
        pusher.cancel()
      }
    }

  // How [socket], run by the coroutine [connection], is closed when its session ends. With a reason, a close frame,
  // which a reading browser answers at once, waited for at most CLOSE_TIMEOUT; without one, or past that, the
  // connection is cancelled, which ends this handler, freeing the session's slot, and Ktor's coroutines for the socket,
  // discarding the frames queued for it. Ktor's close() alone would wait, in its flush, for every frame queued ahead of
  // the close to be written, which for a browser that has stopped reading is for as long as its TCP connection lives.
  // (CIO still holds that connection, with the bytes it had already buffered for it, until the browser reads them or
  // the connection fails: Ktor gives an app no way to drop it sooner.)
  private fun closer(
    socket: DefaultWebSocketServerSession,
    connection: Job,
  ): suspend (CloseReason?) -> Unit =
    { reason ->
      val closed =
        reason != null &&
          withTimeoutOrNull(CLOSE_TIMEOUT) {
            socket.close(reason)
            connection.join()
          } != null
      if (!closed)
        connection.cancel()
    }

  // Ends [session], once however many find it ended: out of the pushes at once, and closed (Session.close) on a
  // coroutine of its own, so no caller, the push loop or a Log out, waits on its browser.
  private fun end(
    session: Session<V, M>,
    reason: CloseReason?,
  ) {
    if (sessions.remove(session)) {
      // Told at once, not when the socket's close ends, which can wait CLOSE_TIMEOUT for a browser that doesn't answer.
      viewChanges.trySend(Unit)
      scope.launch { session.close(reason) }
    }
  }

  /** How many browsers have the page open. */
  val sessionsOpen: Int get() = sessions.size

  /** Starts the server, the push loop, the watches on the site's changes and targeted changes, and telling it views. */
  fun start() {
    server.start()
    scope.launch { pushLoop() }
    // A burst of targeted changes, as an agent sending its changes in a loop, pushes each page they match at most once
    // an interval, as the push loop's wakes are spaced (December 4 audit, #2).
    scope.launch {
      site.targetedChanges.batched(CHANGE_PUSH_INTERVAL).collect { pushToMatching(it) }
    }
    // A burst, as a reader's clicks or a socket's messages, is told at once and then at most once an interval.
    scope.launch {
      viewChanges.receiveAsFlow().spaced(VIEW_PUSH_INTERVAL).collect {
        runCatchingNonFatal { site.viewsChanged(sessions.map { it.view }) }
          .onSuccess { viewsFailures.succeeded() }
          .onFailure { viewsFailures.failed(it) }
      }
    }
    scope.launch {
      site.changes
        // Retire the cached snapshot at each change, so no page renders a state older than it.
        .onEach { snapshots.invalidate() }
        // A burst, such as a fleet reconnecting at once, or an agent registering thousands of paths as it connects,
        // wakes the loop at once and then at most once an interval, rather than once a change: each wake renders and
        // sends every open page.
        .spaced(CHANGE_PUSH_INTERVAL)
        .collect { wake.trySend(Unit) }
    }
  }

  /** Stops the push loop and the server. */
  fun stop() {
    scope.cancel()
    server.stop(GRACE_MILLIS, TIMEOUT_MILLIS)
  }

  /** Wakes on a change or, failing that, on the refresh interval; collects once; fans out. */
  private suspend fun pushLoop() {
    while (scope.isActive) {
      withTimeoutOrNull(settings.refreshInterval) { wake.receive() }
      // Always a collect, never the cache: a tick exists to sample the values that drift.
      if (sessions.isNotEmpty())
        collectForPush()?.also { pushToEvery(it) }
    }
  }

  // Pushes [snapshot] to every open page, or closes it when its login has ended.
  private suspend fun pushToEvery(snapshot: S) {
    sessions.forEach {
      // A page whose login session has ended, by expiring or a restart's losing it, gets no more pushes: its socket
      // closes, and the page, asking for its session, goes to the login page. Log out closes its pages itself. A
      // check, not a request, so an open page doesn't keep its session from going idle.
      if (it.login != null && !logins.isValid(it.login, counts = false))
        end(it, SESSION_ENDED)
      else
        push(it, snapshot)
    }
  }

  // Pushes the recent snapshot at once to the open pages whose view any of [picks] matches, each once, and to no other,
  // for a batch of the site's targeted changes, without waking the push loop. A pick that throws costs only itself, and
  // a collect that throws when no snapshot is usable this push alone; the push loop logs its own collects.
  private suspend fun pushToMatching(picks: Set<(V) -> Boolean>) {
    val targets = LinkedHashSet<Session<V, M>>()
    picks.forEach { matches ->
      runCatchingNonFatal { sessions.filter { session -> session.view?.let(matches) == true } }
        .onSuccess { matchFailures.succeeded() }
        .onFailure { matchFailures.failed(it) }
        .onSuccess { targets += it }
    }
    if (targets.isNotEmpty())
      recentOrNull()?.let { snapshot -> targets.forEach { push(it, snapshot) } }
  }

  // The recent snapshot, for a push the loop doesn't make, or null when the collect threw, which costs only this push:
  // a page's socket stays open, its view recorded, for the loop's next good collect, which logs its own failures
  // (collectForPush). Thrown out of a socket's handler, as its first push's and its messages' were, it closed the
  // socket, and Ktor logged it at ERROR, at every reconnect for as long as collects failed (December 16 review, #60).
  private suspend fun recentOrNull(): S? =
    runCatchingNonFatal { snapshots.recent() }
      .onFailure { logger.debug { "Dashboard push not sent: ${it.simpleClassName}" } }
      .getOrNull()

  // The push loop's snapshot, or null when the collect threw. The loop carries on at its next wake or tick: ending it
  // would leave every page showing live with nothing pushed until a restart. Only the loop's own cancellation, as the
  // server stops, is passed on. The first failure of a run is logged at ERROR, and the rest at DEBUG.
  private suspend fun collectForPush(): S? =
    runCatching { snapshots.fresh() }
      .onSuccess { collectFailures.succeeded() }
      .onFailure { e ->
        currentCoroutineContext().ensureActive()
        collectFailures.failed(e)
      }.getOrNull()

  private suspend fun push(
    session: Session<V, M>,
    snapshot: S,
  ) {
    session.pushing.withLock {
      // An ended session, still in a loop's pass over the sessions, is rendered for no more.
      if (session !in sessions) return
      val frame = render(session, snapshot) ?: return
      // Nothing new for the page, as the site says with an empty frame: nothing is sent, and what the last frame kept
      // stays for the next to compare with.
      if (frame.text.isEmpty()) return
      // Queued, never waiting on the browser. A browser that has stopped reading, its frames filling its outbox, is
      // ended now, rather than left open, holding a slot of maxSessions and rendered for on every push. A frame
      // refused for a closed outbox is a session ending already.
      if (session.outbox.offer(frame.text)) {
        session.sent = frame.sent
      } else {
        logger.debug { "Dashboard push not queued, its browser not taking its frames, so its session is ended" }
        end(session, reason = null)
      }
    }
  }

  // The frame for [session] from [snapshot], or null when the render threw. Rendered apart from the send: a send fails
  // when the browser has gone, which is routine, but a render that throws is a bug in the page; caught with the sends,
  // it froze every session on that page with nothing logged above DEBUG. The first failure of a run is logged at ERROR,
  // and the rest at DEBUG, as the push loop's collects are. Callers hold the session's pushing lock.
  private fun render(
    session: Session<V, M>,
    snapshot: S,
  ): DashboardFrame<M>? =
    runCatching { site.frame(snapshot, session.view, session.sent, routeBase) }
      .onSuccess { session.renderFailed = false }
      .onFailure { e ->
        if (session.renderFailed)
          logger.debug { "Dashboard push failed to render again: ${e.simpleClassName}" }
        else
          logger.error(e) { "Failed to render a dashboard push" }
        session.renderFailed = true
      }.getOrNull()

  /** Claims a session slot, or returns false when maxSessions sessions are already connected. */
  private fun reserveSession(): Boolean {
    val max = settings.maxSessions
    return sessionCount.fetchAndUpdate { if (it < max) it + 1 else it } < max
  }

  /**
   * htmx and its WebSocket extension ([ASSETS]), read from the classpath and gzipped once, at the first request.
   *
   * Once rather than per request: the port may have no authentication, so a request loop would otherwise make the
   * process inflate ~37 KB out of the JAR, and gzip it, without bound.
   */
  private val htmxAssets: Map<String, StaticAsset> by lazy { readResources(ASSETS) }

  /** The site's brand marks, by file name, read from the classpath and gzipped once, as [htmxAssets] are. */
  private val iconAssets: Map<String, StaticAsset> by lazy { readResources(settings.icons) }

  private fun readResources(resources: Map<String, String>): Map<String, StaticAsset> =
    resources.mapNotNull { (name, resource) ->
      javaClass.classLoader.getResourceAsStream(resource)?.use { name to StaticAsset(it.readBytes()) }
    }.toMap()

  companion object {
    /** How often a burst of changes pushes at most, after the first change, which pushes at once. */
    internal val CHANGE_PUSH_INTERVAL = 250.milliseconds

    // How often a burst of a page's messages pushes to it at most, after the first, which pushes at once: well under
    // what a viewer notices, since a message is a click or a filter's change.
    private val VIEW_PUSH_INTERVAL = 100.milliseconds

    /**
     * [this] with its values spaced at least [interval] apart: the first at once, then, after each interval, the latest
     * that came during it, the ones between dropped. Never blocks the emitter, which a dashboard's change source, such
     * as an event bus, must not wait on.
     */
    internal fun <T> Flow<T>.spaced(interval: Duration): Flow<T> =
      conflate().transform {
        emit(it)
        delay(interval)
      }

    /**
     * [this]'s values gathered into sets spaced at least [interval] apart: the first value's at once, then, after each
     * interval, every distinct value that came during it, once each. Never blocks the emitter, as [spaced] doesn't, and
     * drops none, so every page a burst of a site's targeted changes picks is pushed, each once, however many changes
     * picked it. It collects [this] from the moment it's collected, so it misses nothing a hot flow emits after.
     */
    internal fun <T> Flow<T>.batched(interval: Duration): Flow<Set<T>> =
      flow {
        coroutineScope {
          // The values since the last batch, swapped for an empty set as each batch is taken. Guarded by lock.
          val lock = Any()
          var gathered = LinkedHashSet<T>()
          val ready = Channel<Unit>(Channel.CONFLATED)
          launch(start = CoroutineStart.UNDISPATCHED) {
            try {
              this@batched.collect { value ->
                synchronized(lock) { gathered += value }
                ready.trySend(Unit)
              }
            } finally {
              ready.close()
            }
          }
          while (ready.receiveCatching().isSuccess) {
            val batch: Set<T> = synchronized(lock) { gathered.also { gathered = LinkedHashSet() } }
            if (batch.isNotEmpty()) {
              emit(batch)
              delay(interval)
            }
          }
        }
      }

    private val logger = logger {}

    /**
     * Where a page asks whether it may still use the dashboard, under the route base, and, with a `HEAD`, whether the
     * dashboard is up.
     */
    internal const val SESSION_SEGMENT = "session"

    // Generated from libs.versions.toml, whose htmx the build extracts these files from (configureDashboardHtmx).
    internal const val HTMX_VERSION = BuildConfig.HTMX_VERSION

    /**
     * Where the assets are served under the route base. It carries htmx's version because the assets are cached
     * for a year: with a fixed URL, a browser that cached one htmx would keep running it against the markup of the
     * next. The route and the page's script tags both read it, so they cannot disagree.
     */
    internal const val ASSET_DIR = "assets/$HTMX_VERSION"

    /** The only classpath resources this server will serve, by request filename. */
    internal val ASSETS =
      mapOf(
        "htmx.min.js" to "io/prometheus/dashboard/htmx/htmx.min.js",
        "hx-ws.min.js" to "io/prometheus/dashboard/htmx/hx-ws.min.js",
      )

    // The version of the Simple Icons WebJar the build extracts the brand marks from; see HTMX_VERSION.
    internal const val SIMPLE_ICONS_VERSION = BuildConfig.SIMPLE_ICONS_VERSION

    /**
     * Where a site's brand marks ([DashboardSettings.icons]) are served under the route base. It carries the Simple
     * Icons version for the reason [ASSET_DIR] carries htmx's. The route and the page's icon stylesheet both read it.
     */
    internal const val ICON_DIR = "assets/icons/$SIMPLE_ICONS_VERSION"

    // The types of what ASSET_DIR, ICON_DIR, and DashboardAssets.DIR serve, which CachingHeaders lets a browser
    // keep for a year.
    private val CACHED_TYPES = [ContentType.Application.JavaScript, ContentType.Image.SVG]

    private const val ASSET_MAX_AGE_SECS = 31_536_000

    // A year, for any cache, and immutable, so a browser doesn't revalidate it on a reload either, as Firefox does
    // without it: with no ETag to answer one with a 304, each revalidation fetched the asset whole. Ktor's CacheControl
    // has no flag for immutable, and its MaxAge is final.
    private object ImmutableYear : CacheControl(CacheControl.Visibility.Public) {
      override fun toString() = "max-age=$ASSET_MAX_AGE_SECS, public, immutable"
    }

    private val NO_STORE = CacheControl.NoStore(visibility = null)
    private const val GRACE_MILLIS = 2_000L
    private const val TIMEOUT_MILLIS = 5_000L
    private val PING_INTERVAL = 15.seconds
    private const val MAX_INCOMING_FRAME_BYTES = 64L * 1024

    // How long a session's close frame may wait to be written, before its connection is dropped instead. A reading
    // browser takes it at once.
    private val CLOSE_TIMEOUT = 5.seconds

    // Why a page's socket is closed when its login ends. The page then asks for its session and goes to the login page.
    private val SESSION_ENDED = CloseReason(CloseReason.Codes.VIOLATED_POLICY, "The dashboard session ended")

    // What a page that asks whether its socket still works is told, which holds no region to change.
    private const val BLANK = " "

    // What a page's socket is refused with while as many are open as maxSessions allows.
    private const val NO_ROOM = "Too many dashboard sessions"

    // The login session the login check let a request in with, for a page's socket (Session.login).
    private val ACCEPTED_LOGIN = AttributeKey<String>("DashboardAcceptedLogin")

    // How much of a refused Origin or Host its log line shows: room for any real one, a 253-character DNS name with a
    // scheme and a port, so the line still names what to allow, and no more of a client's text.
    private const val SHOWN_HEADER_CHARS = 270

    // A refused request's Origin or Host as its log line shows it: cut and escaped (see AgentValues.shownValue).
    private fun shownHeader(value: String?) = shownValue(value.orEmpty(), SHOWN_HEADER_CHARS)

    /** The largest login form the login route reads; a browser's is a few hundred bytes. */
    internal const val MAX_LOGIN_BODY_BYTES = 4_096

    /** The most wrong logins one address may make in a minute; past it, its logins are refused for the minute. */
    internal const val MAX_BAD_LOGINS_PER_ADDRESS = 10

    /**
     * The most wrong logins from every address together in a minute; past it, every login is refused for the minute,
     * but from an address that logged in rightly within the week.
     */
    internal const val MAX_BAD_LOGINS_OVERALL = 100

    // How long a refused login is told to wait, the limit's window, in seconds.
    private const val RETRY_AFTER_SECS = "60"

    // The longest next the login page carries; a longer one goes to the base.
    internal const val MAX_NEXT_LENGTH = 2_048

    /** The session cookie's name, for the dashboard of [role] (`proxy` or `agent`) on [port]. */
    internal fun cookieName(
      role: String,
      port: Int,
    ) = "prometheus_${role}_dashboard_$port"

    /**
     * Where a login sends the browser: [next] when it is a page of the dashboard at [routeBase], or one of the site's
     * [outsidePages] (with any query or fragment), else where the bare root leads: the site's [home], as the proxy's
     * `/screens`, unless the dashboard is mounted at the root, else the dashboard's base. A path only, not a URL, not a
     * protocol-relative `//host`, nor one a browser reads as one (`/\host`), with no `.` or `..` segment before its
     * query or fragment, written out or as `%2e` (`%2e%2e`), and not the login page itself, so a link to the login page
     * can't send a browser off-site.
     */
    internal fun safeNext(
      next: String?,
      routeBase: String,
      outsidePages: Set<String> = [],
      home: String? = null,
    ): String {
      val path = next.orEmpty()
      val pagePath = path.substringBefore('?').substringBefore('#')
      return if (isPlainPath(path) && isReturnable(pagePath, routeBase, outsidePages))
        path
      else
        home?.takeIf { routeBase.isNotEmpty() } ?: routeBase.ifEmpty { "/" }
    }

    // Whether a login may return to [pagePath], the part of a path before its query or fragment, the only part whose
    // dots a browser resolves: one of the site's pages outside its base, or a page of the dashboard at [routeBase].
    private fun isReturnable(
      pagePath: String,
      routeBase: String,
      outsidePages: Set<String>,
    ) = pagePath in outsidePages || isDashboardPage(pagePath, routeBase)

    // A path, and only a path: not too long, absolute, not protocol-relative, and with no character a browser could
    // read as starting a host (a backslash), nor a control character or whitespace.
    private fun isPlainPath(path: String): Boolean {
      val shaped = path.length <= MAX_NEXT_LENGTH && path.startsWith("/") && !path.startsWith("//")
      return shaped && path.none { it == '\\' || it.isISOControl() || it.isWhitespace() }
    }

    // A page of the dashboard at [routeBase], by the part of a path before its query or fragment: under the base, with
    // no . or .. segment, nor one a browser reads as one once it decodes %2e, in either case, as in %2e%2e or .%2E, and
    // not the login page.
    private fun isDashboardPage(
      pagePath: String,
      routeBase: String,
    ): Boolean {
      val underBase = routeBase.isEmpty() || pagePath == routeBase || pagePath.startsWith("$routeBase/")
      return underBase && pagePath != "$routeBase/login" && pagePath.split('/').none(AgentValues::isDotSegment)
    }

    // Fetch Metadata's header, which every current browser sends with every request, a WebSocket handshake included,
    // but only to an https or localhost origin, and a script such as curl doesn't.
    internal const val SEC_FETCH_MODE = "Sec-Fetch-Mode"

    // Sent by a browser with each page navigation, over plain http too.
    internal const val UPGRADE_INSECURE_REQUESTS = "Upgrade-Insecure-Requests"

    // The headers a browser sends and a script such as curl doesn't (see isBrowser).
    private val BROWSER_HEADERS =
      [SEC_FETCH_MODE, UPGRADE_INSECURE_REQUESTS, HttpHeaders.Origin, HttpHeaders.Referrer]

    /**
     * Whether [request] came from a browser, which must log in on the login page rather than with Basic Auth: it
     * carries a header a browser sends and a script doesn't. Fetch Metadata's [SEC_FETCH_MODE] alone missed every
     * browser on the dashboard's plain http at any address but localhost, where a browser doesn't send it. So also a
     * page navigation ([UPGRADE_INSECURE_REQUESTS], or [wantsPage]'s HTML), an Origin, which a browser sends with every
     * WebSocket handshake and every POST, and a Referer, which it sends with the page's own requests.
     */
    private fun isBrowser(request: ApplicationRequest) =
      BROWSER_HEADERS.any { it in request.headers } || wantsPage(request)

    // A browser's navigation to a page, which the auth check sends to the login page rather than refusing: a GET that
    // takes HTML and isn't htmx's own request.
    private fun wantsPage(request: ApplicationRequest) =
      request.httpMethod == HttpMethod.Get &&
        request.headers[HX_REQUEST_HEADER] == null &&
        request.headers[HttpHeaders.Accept].orEmpty().contains("text/html")

    // A 303, so the browser follows a POST's redirect with a GET.
    private suspend fun ApplicationCall.seeOther(location: String) {
      response.header(HttpHeaders.Location, location)
      respond(HttpStatusCode.SeeOther)
    }

    // Sent by htmx, and by a page's script with each action.
    internal const val HX_REQUEST_HEADER = "HX-Request"

    // Sent by htmx when it fetches a page to restore from its history, which wants the whole page.
    private const val HX_HISTORY_RESTORE_HEADER = "HX-History-Restore-Request"

    /**
     * Whether [request] is htmx swapping a fragment into the page, as a row click does, rather than a navigation, a
     * reload, or a shared link, which want the whole page. htmx marks its own requests with `HX-Request`, except a
     * history restore, which fetches the full URL expecting a full page.
     */
    internal fun isHtmxSwap(request: ApplicationRequest) =
      request.headers[HX_REQUEST_HEADER] == "true" && request.headers[HX_HISTORY_RESTORE_HEADER] != "true"

    /**
     * Whether a WebSocket handshake or an action carrying [origin] may proceed, given the request's [host] header.
     *
     * No Origin is allowed: browsers send one on every WebSocket handshake and every POST, so its absence means a
     * non-browser client, and this check exists to stop a browser being turned against the dashboard. Otherwise the
     * origin must be one a browser sends, an `http` or `https` scheme and a host with an optional port, and match an
     * [allowedOrigins] entry, for a dashboard behind a reverse proxy that rewrites Host, or name the host the request
     * was addressed to -- the dashboard's own page. That host check takes either scheme, since a dashboard behind a
     * reverse proxy that terminates TLS and passes the browser's Host on can't tell which one the browser used; an
     * [allowedOrigins] entry for the origin's host and port pins it, so with `https://dash.example.com` listed,
     * `http://dash.example.com` is refused, though its Host matches. Anything unparseable, including the opaque `null`
     * origin, is refused, and an entry that doesn't parse is ignored.
     *
     * This does not stop DNS rebinding, where the attacker's origin and the Host header agree; see [isHostAllowed].
     */
    internal fun isOriginAllowed(
      origin: String?,
      host: String?,
      allowedOrigins: Collection<String>,
    ): Boolean {
      if (origin == null) return true
      val sent = webOrigin(origin) ?: return false
      val allowed = allowedOrigins.mapNotNull { webOrigin(it.trim().trimEnd('/')) }
      return when {
        sent in allowed -> true
        allowed.any { authorityOf(it) == authorityOf(sent) } -> false
        else -> host != null && authorityOf(sent) == host.lowercase()
      }
    }

    // The default port of each scheme a browser's page can have, which a browser leaves out of an Origin.
    private val DEFAULT_PORTS = mapOf("http" to ":80", "https" to ":443")

    // [value] as a browser writes an origin, <scheme>://<host>[:<port>], lowercased and without its scheme's default
    // port; null unless it is an http or https URL of a host and an optional port alone, with no user info, path,
    // query, or fragment. The authority is read raw, so a host name a browser takes, with an underscore, isn't refused.
    private fun webOrigin(value: String): String? {
      val uri = runCatching { URI(value) }.getOrNull() ?: return null
      val scheme = uri.scheme?.lowercase()
      val defaultPort = DEFAULT_PORTS[scheme] ?: return null
      val authority = uri.rawAuthority?.lowercase().orEmpty()
      val hostOnly = authority.isNotEmpty() && '@' !in authority
      val nothingElse = uri.rawPath.isNullOrEmpty() && uri.rawQuery == null && uri.rawFragment == null
      return if (hostOnly && nothingElse) "$scheme://${authority.removeSuffix(defaultPort)}" else null
    }

    // The host and port of an origin webOrigin wrote.
    private fun authorityOf(origin: String) = origin.substringAfter("://")

    private const val LOCALHOST = "localhost"

    /**
     * Whether a request whose Host header is [host] may proceed, given the [allowlist] built by [hostAllowlist].
     *
     * Protection against DNS rebinding, where an attacker points their own name at the dashboard's address: a
     * rebound browser sends that name as both Origin and Host, so [isOriginAllowed] lets it through. A null
     * [allowlist] -- `allowedHosts` empty, which a login alone leaves ([defaultAllowedHosts]) -- allows every Host.
     * Otherwise the dashboard answers only to an IP address or a name in [allowlist], ignoring the port, case,
     * and a trailing dot. A request with no Host is allowed, since browsers always send one; an empty or unparseable
     * Host is refused. `X-Forwarded-Host` is never consulted: a rebound page is same-origin and can set it.
     */
    internal fun isHostAllowed(
      host: String?,
      allowlist: Set<String>?,
    ): Boolean {
      if (allowlist == null || host == null) return true
      val name = hostName(host) ?: return false
      return InetAddresses.isInetAddress(name) || name in allowlist
    }

    /**
     * The names the dashboard answers to when [allowedHosts] is set: those names, `localhost`, and the host of each
     * [allowedOrigins] entry (a reverse proxy's public name), normalized as [isHostAllowed] normalizes a Host header.
     * Null when [allowedHosts] is empty, which turns the Host check off. An entry that does not parse is ignored.
     * An [allowedOrigins] entry's host is read from its raw authority ([originHost]), so a host name with an
     * underscore, which a browser takes and [isOriginAllowed] allows, counts too: read with `URI.getHost`, which gives
     * none for one, its Host was refused though its Origin was allowed (December 16 review, #61).
     */
    internal fun hostAllowlist(
      allowedHosts: Collection<String>,
      allowedOrigins: Collection<String>,
    ): Set<String>? {
      if (allowedHosts.isEmpty())
        return null
      return buildSet {
        add(LOCALHOST)
        allowedHosts.mapNotNullTo(this) { hostName(it) }
        allowedOrigins.mapNotNullTo(this) { originHost(it) }
      }
    }

    // The host an [allowedOrigins] entry names: its raw authority, less any user info and port. That is the host
    // `URI.getHost` gives, of an entry with a path, user info, or another scheme too, as the allowlist has always
    // taken, and of a name with an underscore, for which `URI.getHost` gives none.
    private fun originHost(entry: String): String? =
      runCatching { URI(entry.trim()).rawAuthority }.getOrNull()?.substringAfterLast('@')?.let(::hostName)

    /**
     * The names a dashboard with no login and no `allowedHosts` answers to (December 4 audit, #33): `localhost`, this
     * machine's name ([machineName], null when its lookup failed), and [listenHost] when it's a name, normalized as
     * [isHostAllowed] normalizes a Host header. Never empty, since `localhost` is always one, so [hostAllowlist] always
     * builds a check from it. An address is left out, since [isHostAllowed] allows every address.
     */
    internal fun defaultAllowedHosts(
      machineName: String?,
      listenHost: String,
    ): List<String> =
      listOfNotNull(LOCALHOST, machineName, listenHost)
        .mapNotNull(::hostName)
        .filterNot { InetAddresses.isInetAddress(it) }
        .distinct()

    // The host part of a Host header, an allowedHosts entry, or an origin's host: port and IPv6 brackets removed,
    // lowercased, and without a trailing dot. Null when empty or unparseable.
    private fun hostName(value: String): String? =
      runCatching { HostAndPort.fromString(value.trim()).host }
        .getOrNull()
        ?.trimEnd('.')
        ?.lowercase()
        ?.takeIf { it.isNotEmpty() }
  }
}
