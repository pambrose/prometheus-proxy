package website;

/** Where an app sends what someone should see, such as a chat channel, for {@link AgentCustomizations}. */
public interface Alerts {
  /**
   * Sends {@code message}.
   *
   * @param message what to send
   */
  void send(String message);
}
