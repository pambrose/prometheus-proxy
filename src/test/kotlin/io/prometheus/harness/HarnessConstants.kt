package io.prometheus.harness

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.common.TestPorts
import io.prometheus.harness.HarnessConfig.MINI
import java.io.File

object HarnessConstants {
  val logger = logger {}

  val HARNESS_CONFIG: HarnessConfig

  init {
    // MINI, as CI runs; the heavier profiles are for load runs (make medium-tests, make xxl-tests).
    val defaultValue = MINI
    val harnessConfigName = System.getenv("HARNESS_CONFIG") ?: defaultValue.name
    HARNESS_CONFIG =
      runCatching {
        HarnessConfig.valueOf(harnessConfigName)
      }.getOrElse {
        logger.warn { "Invalid HARNESS_CONFIG: $harnessConfigName - using $defaultValue" }
        defaultValue
      }
    logger.info { "HarnessConfig: ${HARNESS_CONFIG.name}" }
  }

  const val PROXY_PORT = TestPorts.HARNESS_PROXY_PORT

  const val MIN_DELAY_MILLIS = 400
  const val MAX_DELAY_MILLIS = 600

  const val DEFAULT_SCRAPE_TIMEOUT_SECS = 3

  // The smallest chunk size agent.chunkContentSizeKbs takes, so the standard suite's scrapes are cut into many chunks.
  // It was 5 bytes, passed under a key that doesn't exist, so the specs ran at the default 32 KB (November #41). Bytes
  // can't be set through config, and at 5 bytes proxyCallTest's largest target, about 250 KB gzipped, is 50,000 chunks
  // a scrape: set by hand, the Netty suite ran past its time budget, and the in-process one out of heap (see
  // AgentGrpcStreamRetentionTest).
  const val DEFAULT_CHUNK_SIZE_KBS = 1

  // An agent that notices a lost connection within a second or two and reconnects a second later: it heartbeats after a
  // second without sending, checks every 200ms, and pauses a second before each reconnect.
  val FAST_RECONNECT_ARGS = [
    "-Dagent.internal.heartbeatMaxInactivitySecs=1",
    "-Dagent.internal.heartbeatCheckPauseMillis=200",
    "-Dagent.internal.reconnectPauseSecs=1",
  ]

  // Has a proxy tell an agent of another identity, or of the other mode, that a path is free as soon as it is, not once
  // the agent that left it has had time to come back, so a spec sees how soon the agent acts on it.
  const val FREED_AT_ONCE = "-Dproxy.internal.freedPathNoticeDelaySecs=0"

  private const val HARNESS_CONFIG_FILE = "config/test-configs/harness.conf"
  private const val JUNIT_FILE = "config/test-configs/junit-test.conf"

  // Tests run from the project root. A missing file used to fall back to a copy on GitHub master, which hid a
  // renamed or deleted config and quietly tested against whatever master held.
  internal fun localConfigFile(path: String): String {
    require(File(path).exists()) { "Test config file not found: $path" }
    return path
  }

  val CONFIG_ARG = ["--config", localConfigFile(HARNESS_CONFIG_FILE)]

  val OPTIONS_CONFIG = localConfigFile(JUNIT_FILE)
}
