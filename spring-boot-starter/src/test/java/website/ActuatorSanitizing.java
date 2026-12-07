package website;

// The docs site's Spring Boot Starter page shows this class, from here to its end marker; StarterExamplesTest runs it.
// --8<-- [start:actuator-sanitizer]
import org.springframework.boot.actuate.endpoint.SanitizingFunction;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class ActuatorSanitizing {
  // Masks the agent's secrets in what Actuator's env and configprops endpoints show: the keys Spring Boot calls likely
  // sensitive, such as token, client-key, and password, and those ending in pem, which it doesn't, such as
  // settings.tls.privateKeyPem and PRIVATE_KEY_PEM
  @Bean
  SanitizingFunction agentSecretsSanitizer() {
    return SanitizingFunction.sanitizeValue().ifLikelySensitive().ifKeyEndsWith("pem");
  }
}
// --8<-- [end:actuator-sanitizer]
