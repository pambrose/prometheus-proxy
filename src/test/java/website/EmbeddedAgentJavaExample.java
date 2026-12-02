package website;

// --8<-- [start:embedded-java]
import io.prometheus.Agent;
import io.prometheus.agent.EmbeddedAgentInfo;

public class EmbeddedAgentJavaExample {
  public static void main(String[] args) {
    // Start the agent in the background. false makes a config error throw instead of exiting the JVM; a third
    // argument, false, would leave out the startup banner. The agent stops when the block ends, however it ends.
    try (EmbeddedAgentInfo agentInfo = Agent.startAsyncAgent("agent-config.conf", false)) {
      System.out.println("Agent started: " + agentInfo.getAgentName());

      // Your application code runs here...
      // The agent runs in background threads
    }
  }
}
// --8<-- [end:embedded-java]
