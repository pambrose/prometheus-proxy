package io.prometheus.harness

enum class HarnessConfig(
  val httpServerCount: Int,
  val pathCount: Int,
  val sequentialQueryCount: Int,
  val parallelQueryCount: Int,
  val concurrentClients: Int,
  val addRemoveReps: Int,
  val proxyCallTimeoutSecs: Int,
) {
  // What CI runs. Small, but with more than one of each, so scrapes and registrations are in flight at once: with one
  // of each, the parallel phase sent one scrape, the concurrent add-and-remove launched one coroutine, only server 0
  // was built, and the agent ran one scrape at a time (December 16 tests review, #14). The agent's concurrentClients is
  // at least HarnessTests.CONCURRENT_SCRAPES, which concurrentScrapeTest holds in flight at its target at once.
  MINI(
    httpServerCount = 3,
    pathCount = 3,
    sequentialQueryCount = 1,
    parallelQueryCount = 8,
    concurrentClients = 4,
    addRemoveReps = 20,
    proxyCallTimeoutSecs = 30,
  ),
  SMALL(
    httpServerCount = 3,
    pathCount = 25,
    sequentialQueryCount = 500,
    parallelQueryCount = 5,
    concurrentClients = 50,
    addRemoveReps = 500,
    proxyCallTimeoutSecs = 30,
  ),
  MEDIUM(
    httpServerCount = 5,
    pathCount = 50,
    sequentialQueryCount = 1000,
    parallelQueryCount = 10,
    concurrentClients = 100,
    addRemoveReps = 1000,
    // 1000 sequential scrapes take ~29s on an idle machine; under full-suite/CI CPU
    // contention that can more than double. 150s leaves ~5x headroom over the isolated
    // baseline so the phase no longer brushes its own withTimeout ceiling under load.
    proxyCallTimeoutSecs = 150,
  ),
  LARGE(
    httpServerCount = 10,
    pathCount = 100,
    sequentialQueryCount = 2000,
    parallelQueryCount = 20,
    concurrentClients = 200,
    addRemoveReps = 3000,
    proxyCallTimeoutSecs = 120,
  ),
  XLARGE(
    httpServerCount = 20,
    pathCount = 250,
    sequentialQueryCount = 5000,
    parallelQueryCount = 30,
    concurrentClients = 500,
    addRemoveReps = 5000,
    proxyCallTimeoutSecs = 240,
  ),
  XXLARGE(
    httpServerCount = 30,
    pathCount = 500,
    sequentialQueryCount = 10000,
    parallelQueryCount = 100,
    concurrentClients = 1000,
    addRemoveReps = 10000,
    proxyCallTimeoutSecs = 480,
  ),
}
