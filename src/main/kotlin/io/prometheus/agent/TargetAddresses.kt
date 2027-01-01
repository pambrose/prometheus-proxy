package io.prometheus.agent

import com.google.common.base.Ticker
import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import java.net.InetAddress
import java.time.Duration

/**
 * The addresses of targets' names, which [find] looks up, blocking.
 *
 * The JVM keeps what it finds for 30 seconds, but for 2 once the standalone agent has asked it to on a Docker network
 * (see [forgetAddressesSoon]), so that the agent follows a container's name. Docker asks the machine's DNS server for
 * any other name, and waiting for its answer at each scrape, an agent with many targets outside Docker fell behind and
 * their scrapes timed out. So there the agent sets [keepsDotted], and the address of a name with a dot in it, as those
 * outside Docker have and few containers do, is kept here for the JVM's usual 30 seconds. An HTTPS target reached
 * through an HTTP proxy of the JVM's isn't looked up here: the engine has the JVM do it.
 */
internal class TargetAddresses(
  ticker: Ticker = Ticker.systemTicker(),
  private val find: (String) -> List<String>,
) {
  private val kept: Cache<String, List<String>> =
    CacheBuilder.newBuilder().ticker(ticker).expireAfterWrite(KEPT_FOR).build()

  /** Whether the addresses of a name with a dot are kept here, as the JVM has been asked to forget them soon. */
  @Volatile
  var keepsDotted = false

  /**
   * The addresses of [host], in the order to dial them. A scrape that runs out of time can't interrupt the JVM's
   * lookup, so what that finds is still kept, for a scrape within the 30 seconds.
   */
  fun of(host: String): List<String> =
    if (keepsDotted && '.' in host)
      kept.getIfPresent(host) ?: find(host).also { kept.put(host, it) }
    else
      find(host)

  companion object {
    private val KEPT_FOR = Duration.ofSeconds(30)

    /** The JVM's lookup of a name. */
    fun lookUp(host: String): List<String> = InetAddress.getAllByName(host).map { it.hostAddress }
  }
}
