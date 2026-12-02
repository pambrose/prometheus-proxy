package website

// --8<-- [start:embedded-kotlin]
import io.prometheus.Agent

fun main() {
  // Start the agent in the background. It stops when the block ends, however it ends.
  Agent.startAsyncAgent(
    configFilename = "agent-config.conf",
    exitOnMissingConfig = false,
  ).use { agentInfo ->
    println("Agent started: ${agentInfo.agentName}")

    // Your application code runs here...
    // The agent runs in background coroutines
  }
}
// --8<-- [end:embedded-kotlin]
