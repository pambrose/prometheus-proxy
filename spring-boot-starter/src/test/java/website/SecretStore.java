package website;

/** An app's secret store, for {@link AgentCustomizations}. */
public interface SecretStore {
  /**
   * The secret named {@code name}.
   *
   * @param name the secret's name
   * @return the secret
   */
  String read(String name);
}
