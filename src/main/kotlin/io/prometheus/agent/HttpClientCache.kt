package io.prometheus.agent

import com.pambrose.common.util.runCatchingCancellable
import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.ktor.client.HttpClient
import io.ktor.http.Url
import io.prometheus.common.shownSummary
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.TimeSource.Monotonic

/**
 * LRU cache for Ktor [HttpClient] instances keyed by a target's login and by what its certificate has to name.
 *
 * Caches HTTP clients to avoid creating a new client per scrape request. Entries are
 * evicted when they exceed [maxAge], sit idle longer than [maxIdleTime], or when the
 * cache exceeds [maxCacheSize] (least-recently-used eviction). A background coroutine
 * periodically cleans up expired entries. Credential-based keys are masked in logs to
 * prevent leaking secrets.
 *
 * @param maxCacheSize maximum number of cached clients
 * @param maxAge maximum lifetime of a cache entry
 * @param maxIdleTime maximum idle time before an entry is considered expired
 * @param cleanupInterval interval between background cleanup sweeps
 * @param timeSource clock that entry ages and idle times are measured on
 * @param sweeperDispatcher where the cleanup sweeper runs
 * @see AgentHttpService
 */
internal class HttpClientCache(
  private val maxCacheSize: Int = 100,
  private val maxAge: Duration = 30.minutes,
  private val maxIdleTime: Duration = 10.minutes,
  private val cleanupInterval: Duration = 5.minutes,
  // Where entry ages and idle times are measured; injectable so tests advance time instead of sleeping.
  private val timeSource: TimeSource = Monotonic,
  // Injectable so a test runs each sweep on a test dispatcher
  sweeperDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
  // A single access-ordered LinkedHashMap (accessOrder = true) is both the cache and the recency
  // tracker: get() moves an entry to the most-recently-used end, so the least-recently-used entry is
  // always the iteration head -- O(1) eviction, no parallel recency map (finding 25). Every access is
  // under accessMutex, so the plain map is safe; cacheSize mirrors the size for a lock-free
  // currentCacheSize() read by the agent_client_cache_size gauge (Bug #12).
  private val cache = LinkedHashMap<String, CacheEntry>(INITIAL_CAPACITY, LOAD_FACTOR, true)
  private val cacheSize = AtomicInt(0)

  private val accessMutex = Mutex()

  // closeQuietly rethrows JVM Errors so the agent can terminate rather than run on corrupted, but this
  // scope has no parent link to the agent's job -- an Error escaping the sweeper below would kill it
  // and reach the default handler, leaking every future expired client with no trace in our logs. The
  // handler cannot keep the coroutine alive, so it exists to make that death loud instead of silent.
  private val sweeperErrorHandler =
    CoroutineExceptionHandler { _, e ->
      logger.error(e) { "HTTP client cache sweeper terminated: expired clients will no longer be evicted" }
    }
  private val scope = CoroutineScope(sweeperDispatcher + SupervisorJob() + sweeperErrorHandler)

  // Set to true (under accessMutex) by close(). Once closed, getOrCreateClient() rejects new
  // requests, preventing an in-flight scrape racing shutdown from creating and caching a fresh
  // HttpClient into the now-dead cache (whose cleanup coroutine is cancelled) — which would leak
  // that client until JVM exit. Especially relevant for embedded agents restarted in a host JVM.
  private var closed = false

  // Clients removed via removeEntry() that are not in use and need to be closed.
  // Only accessed while holding accessMutex. Drained after releasing the mutex
  // so that potentially slow HttpClient.close() calls don't block other cache operations.
  private val pendingCloses: MutableList<HttpClient> = []

  // Started by the first createAndCacheClient() rather than at construction. An Agent builds this cache in its
  // constructor, ahead of steps that can still throw, and a sweeper already running would outlive that failed
  // construction with nothing left to cancel it. Until a client exists there is nothing to sweep anyway.
  private val sweeper: Job =
    scope.launch(start = CoroutineStart.LAZY) {
      while (isActive) {
        delay(cleanupInterval)
        val clientsToClose =
          runCatchingCancellable {
            accessMutex.withLock {
              cleanupExpiredEntries()
              drainPendingCloses()
            }
          }.getOrElse { e ->
            logger.error(e) { "Error during HTTP client cache cleanup" }
            []
          }
        clientsToClose.forEach { closeQuietly(it) }
      }
    }

  class CacheEntry(
    val client: HttpClient,
    // Monotonic TimeMarks rather than epoch millis so an NTP wall-clock step can't mass-evict or
    // immortalize entries, matching the rest of the project (finding 33).
    val createdAt: TimeMark = Monotonic.markNow(),
    var lastAccessedAt: TimeMark = Monotonic.markNow(),
  ) {
    private val markedForClose = AtomicBoolean(false)
    private val inUseCount = AtomicInt(0)

    private fun isMarkedForClose() = markedForClose.load()

    private fun markInUse() = inUseCount.incrementAndFetch()

    private fun markNotInUse() = inUseCount.decrementAndFetch()

    fun isInUse() = inUseCount.load() > 0

    private fun isNotInUse() = !isInUse()

    // Called with mutex
    fun markForClose() = markedForClose.store(true)

    // Called with mutex
    fun onStartWithClient() = markInUse()

    // Called with mutex. Returns true if the client should be closed outside the lock.
    fun onDoneWithClient(): Boolean {
      markNotInUse()
      return isNotInUse() && isMarkedForClose()
    }
  }

  // A basic-auth credential pair. Modeling username+password as a single non-nullable value object
  // (rather than two independent nullables on ClientKey) makes the "both-or-neither" invariant
  // unrepresentable to violate and removes the need for !! at the use sites. A data class, since ClientKey's equality
  // is its, but whose toString() masks the password, as ClientKey's masks both, so a string naming one can't log it.
  data class Credentials(
    val username: String,
    val password: String,
  ) {
    override fun toString() = "Credentials(username=$username, password=***)"
  }

  // An HTTPS target's client checks its certificate for [certificateName], so one made for one kind of host, or for one
  // address, is never used for another. Targets over plain HTTP share the client of those with host names.
  data class ClientKey(
    val credentials: Credentials?,
    val certificateName: CertificateName = CertificateName.HOST_NAME,
  ) {
    // The login a URL gives, where a missing password is an empty one, as curl and browsers take it. An empty user name
    // with no password, which a variable left unset makes of a login, is none.
    constructor(
      username: String?,
      password: String?,
      certificateName: CertificateName = CertificateName.HOST_NAME,
    ) : this(
      username?.takeIf { it.isNotEmpty() || password != null }?.let { Credentials(it, password.orEmpty()) },
      certificateName,
    )

    constructor(url: Url) : this(url.user, url.password, CertificateName.of(url))

    fun hasAuth() = credentials != null

    override fun toString() = maskedKey()

    // Mask credentials to avoid logging sensitive data
    internal fun maskedKey() = (if (hasAuth()) "***:***" else NO_AUTH) + certificateSuffix()

    // Cache-map key derived from a salted HMAC of the credentials rather than the raw
    // "username:password". This keeps the plaintext password out of the long-lived map key (which
    // would otherwise sit on the heap for the cache lifetime, up to maxAge). Residual exposure
    // remains and is by design: this ClientKey instance and the built HttpClient still hold the raw
    // credentials in memory — basic-auth requires them to issue requests — so this only removes the
    // extra long-lived plaintext copy, not all of them.
    internal fun cacheKey() =
      (credentials?.let { credentialDigest("${it.username}:${it.password}") } ?: NO_AUTH) + certificateSuffix()

    private fun certificateSuffix() = if (certificateName == CertificateName.HOST_NAME) "" else " $certificateName"

    companion object {
      internal const val NO_AUTH = "__no_auth__"

      private const val SALT_BYTES = 16
      private const val HMAC_ALGORITHM = "HmacSHA256"

      // Per-process random salt: the digest is stable within a run (so equal credentials map to the
      // same cache entry) but is not a plain, precomputable hash of the credentials.
      private val SALT: ByteArray = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }

      private fun credentialDigest(credentials: String): String =
        Mac.getInstance(HMAC_ALGORITHM)
          .apply { init(SecretKeySpec(SALT, HMAC_ALGORITHM)) }
          .doFinal(credentials.toByteArray(Charsets.UTF_8))
          .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
  }

  fun currentCacheSize() = cacheSize.load()

  // Visible for testing: whether the cleanup sweeper has been started and not yet cancelled.
  internal val isSweeperRunning: Boolean get() = sweeper.isActive

  // When an entry is returned from the cache, it is marked as in use.
  suspend fun getOrCreateClient(
    key: ClientKey,
    clientFactory: () -> HttpClient,
  ): CacheEntry {
    val cacheKey = key.cacheKey()
    val maskedString = key.maskedKey()

    val (entry, clientsToClose) =
      accessMutex.withLock {
        check(!closed) { "HttpClientCache is closed" }
        // cache[cacheKey] is a get(): on an accessOrder LinkedHashMap it also marks the entry MRU.
        val result = cache[cacheKey]?.let { existing ->
          if (isEntryValid(existing)) {
            existing.lastAccessedAt = timeSource.markNow()
            logger.debug { "Using cached HTTP client for key: $maskedString" }
            existing.onStartWithClient()
            existing
          } else {
            logger.debug { "Removing expired HTTP client for key: $maskedString" }
            removeEntry(cacheKey)
            null
          }
        } ?: createAndCacheClient(cacheKey, maskedString, clientFactory).apply { onStartWithClient() }

        result to drainPendingCloses()
      }

    clientsToClose.forEach { closeQuietly(it) }
    return entry
  }

  // When an agent is done with client for a given scrape, the entry is marked as not in use.
  // If the entry is no longer in use and marked for close, the client is closed outside the
  // mutex to avoid blocking other cache operations during a potentially slow I/O close.
  //
  // NonCancellable: callers release from a finally, which runs in an already-cancelled coroutine when the scrape
  // was cancelled -- by its timeout, or the connection dropping. A cancelled withLock throws instead of waiting
  // whenever the lock is held, which left the entry marked in use forever, so neither eviction nor close() ever
  // closed its client.
  suspend fun onFinishedWithClient(entry: CacheEntry) {
    val shouldClose =
      withContext(NonCancellable) {
        accessMutex.withLock {
          entry.onDoneWithClient()
        }
      }
    if (shouldClose) {
      closeQuietly(entry.client)
    }
  }

  // Called with mutex
  private fun createAndCacheClient(
    keyString: String,
    maskedKey: String,
    clientFactory: () -> HttpClient,
  ): CacheEntry {
    if (cache.size >= maxCacheSize)
      evictLeastRecentlyUsed()

    // A no-op once the sweeper has started, or after close() has cancelled it.
    sweeper.start()
    val now = timeSource.markNow()
    val entry = CacheEntry(clientFactory(), createdAt = now, lastAccessedAt = now)
    cache[keyString] = entry
    cacheSize.store(cache.size)
    logger.info { "Created and cached HTTP client for key: $maskedKey" }
    return entry
  }

  private fun isEntryValid(entry: CacheEntry): Boolean =
    entry.createdAt.elapsedNow() < maxAge && entry.lastAccessedAt.elapsedNow() < maxIdleTime

  // Called with mutex
  private fun evictLeastRecentlyUsed() {
    // accessOrder = true keeps the least-recently-used entry at the iteration head.
    val lruKey = cache.keys.firstOrNull()
    if (lruKey != null) {
      // The cache key for authenticated clients is a salted digest (non-sensitive), but mask it
      // anyway so eviction logs never expose a per-credential identifier; a key with no login is left as-is.
      val logKey = if (lruKey.startsWith(ClientKey.NO_AUTH)) lruKey else "***:***"
      logger.info { "Evicting LRU HTTP client for key: $logKey" }
      removeEntry(lruKey)
    }
  }

  // Called with mutex. Marks the entry for close. If the entry is not in use,
  // adds its client to pendingCloses for closing outside the lock.
  private fun removeEntry(keyString: String) {
    val entry = cache.remove(keyString)
    if (entry != null) {
      cacheSize.store(cache.size)
      entry.markForClose()
      if (!entry.isInUse()) {
        pendingCloses += entry.client
      }
      // In-use entries will be closed when the last user calls onFinishedWithClient()
    }
  }

  // Called with mutex. Returns and clears the pending-close list.
  private fun drainPendingCloses(): List<HttpClient> {
    if (pendingCloses.isEmpty()) return []
    return pendingCloses.toList().also { pendingCloses.clear() }
  }

  // Called with mutex
  private fun cleanupExpiredEntries() {
    val expiredKeys = cache.entries
      .filter { !isEntryValid(it.value) }
      .map { it.key }

    if (expiredKeys.isNotEmpty()) {
      logger.debug { "Cleaning up ${expiredKeys.size} expired HTTP clients" }
      expiredKeys.forEach { removeEntry(it) }
    }
  }

  suspend fun close() {
    // Cancel the scope first, before acquiring the mutex, to stop the cleanup coroutine.
    // The old code called scope.cancel() inside accessMutex.withLock, which could deadlock
    // if the cleanup coroutine held the mutex when close() tried to acquire it via runBlocking.
    scope.cancel()

    val clientsToClose: MutableList<HttpClient> = []
    accessMutex.withLock {
      cache.values.forEach { entry ->
        entry.markForClose()
        if (!entry.isInUse()) {
          // Entry is not in use — safe to close immediately
          clientsToClose += entry.client
        }
        // In-use entries will be closed when the last user calls onFinishedWithClient()
      }
      // Drain any pending closes from prior removeEntry() calls
      clientsToClose += drainPendingCloses()
      cache.clear()
      cacheSize.store(0)
      // Set the terminal flag in the same critical section that clears the map, so there is no
      // window where getOrCreateClient() could repopulate the cache after this point.
      closed = true
    }
    // Close clients outside the lock to avoid blocking
    clientsToClose.forEach { closeQuietly(it) }
  }

  suspend fun getCacheStats(): CacheStats =
    accessMutex.withLock {
      val validEntries = cache.values.count { isEntryValid(it) }
      CacheStats(
        totalEntries = cache.size,
        validEntries = validEntries,
        expiredEntries = cache.size - validEntries,
      )
    }

  data class CacheStats(
    val totalEntries: Int,
    val validEntries: Int,
    val expiredEntries: Int,
  )

  companion object {
    private val logger = logger {}

    private const val INITIAL_CAPACITY = 16
    private const val LOAD_FACTOR = 0.75f

    // Closes a client, swallowing and logging any Exception so it can never propagate. Critical for the
    // background sweeper loop: a throwing HttpClient.close() there would break out of the while(isActive)
    // loop and kill the sweeper permanently, leaking every future expired client (finding 9). At the
    // batch-close sites it also keeps one bad close() from aborting the remaining closes.
    //
    // Deliberately catches Exception, not Throwable: a JVM Error means the agent should terminate
    // rather than continue in a corrupted state, matching Agent.handleConnectionFailure,
    // AgentHttpService.failedResults, and AgentGrpcService.connectAgent. Catching Exception is
    // enough to meet finding 9's goal. HttpClient.close() does not suspend, so no CancellationException
    // can arise here.
    internal fun closeQuietly(client: HttpClient) {
      runCatching { client.close() }
        .onFailure { e ->
          // Re-throw JVM Errors (OutOfMemoryError, StackOverflowError, etc.) so the agent terminates
          // instead of running in a corrupted state. Mirrors the Error-rethrow policy at
          // AgentHttpService.failedResults(), Agent.handleConnectionFailure(), and connectAgent().
          if (e is Error)
            throw e

          logger.warn(e) { "Error closing HTTP client: ${e.shownSummary}" }
        }
    }
  }
}
