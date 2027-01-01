@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import ch.qos.logback.classic.Level
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.prometheus.common.ConfigLoadException
import io.prometheus.common.TestCerts.CA_CERT
import io.prometheus.common.TestCerts.read
import io.prometheus.common.TlsMaterial
import io.prometheus.common.captureLogs

// A setting fromEnvironment() read that the agent refuses as it starts names the variable the app set, as well as the
// setting, and never the value; one set from code keeps the agent's own message.
class EnvironmentSettingTest : StringSpec() {
  // What start() throws for [config], with [agentEnv] as the agent's own variables, none by default.
  private fun EmbeddedAgentConfig.refused(agentEnv: Map<String, String> = emptyMap()): ConfigLoadException {
    val outcome = runCatching { start(logBanner = false, env = agentEnv::get) }
    outcome.getOrNull()?.shutdown()
    return outcome.exceptionOrNull().shouldBeInstanceOf<ConfigLoadException>()
  }

  // The messages of [e] and its causes
  private fun messages(e: Throwable) = generateSequence(e) { it.cause }.map { it.toString() }.toList()

  init {
    "an endpoint the agent can't use names PROMETHEUS_PROXY and agent.proxy.endpoints" {
      val refused = embeddedAgent { fromEnvironment(mapOf("PROMETHEUS_PROXY" to "proxy:abc")::get) }.refused()

      refused.message shouldBe
        "Invalid configuration: PROMETHEUS_PROXY, read by fromEnvironment() for agent.proxy.endpoints: " +
        "Invalid port in 'proxy:abc': 'abc' is not a valid integer"
      refused.cause.shouldBeInstanceOf<IllegalArgumentException>()
    }

    "a URL in PROMETHEUS_PROXY is refused as what it should be, without its login" {
      val env = mapOf("PROMETHEUS_PROXY" to "https://bob:$SECRET@proxy.example.com/")
      val refused = embeddedAgent { fromEnvironment(env::get) }.refused()

      refused.message shouldBe
        "Invalid configuration: PROMETHEUS_PROXY, read by fromEnvironment() for agent.proxy.endpoints: " +
        "Proxy endpoint 'https://***@proxy.example.com/' isn't a host and port: " +
        "write only those, such as proxy.example.com:443"
      messages(refused).filter { SECRET in it }.shouldBeEmpty()
    }

    "a certificate that isn't PEM names PROMETHEUS_PROXY_CERT and the setting, never the value" {
      val env = mapOf("PROMETHEUS_PROXY" to "proxy:50051", "PROMETHEUS_PROXY_CERT" to "not-a-certificate-$SECRET")

      val refused = embeddedAgent { fromEnvironment(env::get) }.refused()

      refused.message shouldBe
        "$CERT_REFUSED: trustCertCollectionPem is neither PEM text nor the base64 of PEM text"
      messages(refused).filter { SECRET in it }.shouldBeEmpty()
    }

    "a token no gRPC header can carry names PROMETHEUS_AGENT_TOKEN and the setting, never the value" {
      val env = mapOf("PROMETHEUS_PROXY" to "proxy:50051", "PROMETHEUS_AGENT_TOKEN" to "tok\t$SECRET")

      val refused = embeddedAgent { fromEnvironment(env::get) }.refused()

      refused.message shouldStartWith
        "Invalid configuration: PROMETHEUS_AGENT_TOKEN, read by fromEnvironment() for agent.agentToken: agentToken " +
        "has a character a gRPC header can't carry"
      messages(refused).filter { SECRET in it }.shouldBeEmpty()
    }

    "PEM that holds no certificate names PROMETHEUS_PROXY_CERT, never the body" {
      val env = mapOf("PROMETHEUS_PROXY" to "proxy:50051", "PROMETHEUS_PROXY_CERT" to BAD_CERT)

      val refused = embeddedAgent { fromEnvironment(env::get) }.refused()

      refused.message shouldBe
        "$CERT_REFUSED: Input stream does not contain valid certificates."
      messages(refused).filter { SECRET in it }.shouldBeEmpty()
    }

    // As startIfConfigured logs it, which an app's log shows
    "startIfConfigured logs the variable a refused setting came from" {
      val config =
        embeddedAgent {
          fromEnvironment(mapOf("PROMETHEUS_PROXY" to "proxy:50051", "PROMETHEUS_PROXY_CERT" to "not PEM")::get)
        }

      val errors =
        captureLogs<EmbeddedAgentConfig>(Level.DEBUG) {
          config.startIfConfigured(onFailure = null, env = { null }) { config.start(logBanner = false) { null } }
            .shouldBeNull()
        }.filter { it.level == Level.ERROR }

      errors.single().formattedMessage shouldBe
        "The Prometheus agent could not start, so it stays off: Invalid configuration: PROMETHEUS_PROXY_CERT, read " +
        "by fromEnvironment() for agent.tls.trustCertCollectionPem: trustCertCollectionPem is neither PEM text nor " +
        "the base64 of PEM text"
    }

    // The agent takes any token or authority as it starts: the proxy refuses a wrong token once the agent connects
    "the agent refuses no token or authority as it starts, so neither is checked" {
      EnvironmentSetting.TOKEN.rejection("any token at all").shouldBeNull()
      EnvironmentSetting.AUTHORITY.rejection("not a host name").shouldBeNull()
      EnvironmentSetting.PROXY.rejection("proxy.example.com:50051").shouldBeNull()
      EnvironmentSetting.CERT.rejection(read(CA_CERT)).shouldBeNull()
      EnvironmentSetting.check(
        mapOf(EnvironmentSetting.TOKEN to "any token at all", EnvironmentSetting.AUTHORITY to "not a host name"),
        env = { null },
      )
    }

    // The agent uses its own variable's value, so a bad PROMETHEUS_PROXY is beside the point
    "a setting the agent's own variable sets isn't checked as the variable fromEnvironment read" {
      EnvironmentSetting.check(
        mapOf(EnvironmentSetting.PROXY to "proxy:abc", EnvironmentSetting.CERT to "not PEM"),
        env = mapOf("PROXY_HOSTNAME" to "proxy:50051", "TRUST_CERT_COLLECTION_PEM" to "set")::get,
      )
    }

    // The agent reads a blank PROXY_HOSTNAME as unset, and dials PROMETHEUS_PROXY's endpoints, so they're checked as
    // the variable's, as without PROXY_HOSTNAME; any other variable of the agent's, empty, is its value
    "a blank PROXY_HOSTNAME leaves PROMETHEUS_PROXY the agent's to check" {
      shouldThrow<ConfigLoadException> {
        EnvironmentSetting.check(
          mapOf(EnvironmentSetting.PROXY to "proxy:abc"),
          env = mapOf("PROXY_HOSTNAME" to " ")::get,
        )
      }.message shouldBe
        "Invalid configuration: PROMETHEUS_PROXY, read by fromEnvironment() for agent.proxy.endpoints: " +
        "Invalid port in 'proxy:abc': 'abc' is not a valid integer"

      EnvironmentSetting.check(
        mapOf(EnvironmentSetting.CERT to "not PEM"),
        env = mapOf("TRUST_CERT_COLLECTION_PEM" to "")::get,
      )
    }

    // As BaseOptions.failOnInvalidConfig reads the agent's own check of the same material: only a value a check
    // refuses, an IllegalArgumentException, is the variable's. A JVM Error, such as a NoClassDefFoundError from a Netty
    // at the wrong version, is the runtime's, and was reported as an invalid PROMETHEUS_PROXY_CERT (December 16
    // review, #43).
    "an Error from a check propagates rather than being the variable's rejection" {
      mockkObject(TlsMaterial)
      val thrown =
        try {
          every { TlsMaterial.checkTrustCollection(any(), any()) } throws NoClassDefFoundError(MISSING_CLASS)
          runCatching { EnvironmentSetting.CERT.rejection("any certificate") }.exceptionOrNull()
        } finally {
          unmockkObject(TlsMaterial)
        }

      thrown.shouldBeInstanceOf<NoClassDefFoundError>().message shouldBe MISSING_CLASS
    }

    "a setting set from code after fromEnvironment keeps the agent's own message" {
      val env = mapOf("PROMETHEUS_PROXY" to "proxy:50051", "PROMETHEUS_PROXY_CERT" to read(CA_CERT))

      embeddedAgent {
        fromEnvironment(env::get)
        proxy = "proxy:abc"
      }.refused().message shouldBe "Invalid configuration: Invalid port in 'proxy:abc': 'abc' is not a valid integer"

      embeddedAgent {
        fromEnvironment(env::get)
        setting("tls.trustCertCollectionPem", "not PEM")
      }.refused().message shouldBe
        "Invalid configuration: trustCertCollectionPem is neither PEM text nor the base64 of PEM text"

      embeddedAgent {
        fromEnvironment(env::get)
        trustCertificatePem(pem = "not PEM")
      }.refused().message shouldBe
        "Invalid configuration: trustCertCollectionPem is neither PEM text nor the base64 of PEM text"
    }

    // setting() comes last in the tree, so it takes precedence over fromEnvironment() whatever their order: a variable
    // a setting() called before it shadows isn't the agent's to use, so it isn't checked either. It was, so the Ktor
    // plugin's and the Spring Boot starter's settings keys, which they apply before the app's code calls
    // fromEnvironment(), failed the start for a variable the agent would never have read (November 26 review, #23).
    // The agent's own message here is about the setting's value, so the variable's wasn't checked.
    "a setting set from code before fromEnvironment shadows the variable, which isn't checked" {
      embeddedAgent {
        setting("proxy.endpoints", ["proxy:xyz"])
        fromEnvironment(mapOf("PROMETHEUS_PROXY" to "proxy:abc")::get)
      }.refused().message shouldBe "Invalid configuration: Invalid port in 'proxy:xyz': 'xyz' is not a valid integer"

      val env = mapOf("PROMETHEUS_PROXY" to "proxy:abc", "PROMETHEUS_PROXY_CERT" to "env not PEM")
      embeddedAgent {
        setting("proxy.endpoints", ["proxy:50051"])
        setting("tls.trustCertCollectionPem", "setting not PEM")
        fromEnvironment(env::get)
      }.refused().message shouldBe
        "Invalid configuration: trustCertCollectionPem is neither PEM text nor the base64 of PEM text"
    }

    // A setting of a section, such as tls, replaces the whole section in the tree, the variable's key with it
    "a setting of the variable's key, or of the section it's in, shadows the variable" {
      EnvironmentSetting.CERT.shadowedBy("tls.trustCertCollectionPem") shouldBe true
      EnvironmentSetting.CERT.shadowedBy("tls") shouldBe true
      EnvironmentSetting.CERT.shadowedBy("tl") shouldBe false
      EnvironmentSetting.CERT.shadowedBy("tls.overrideAuthority") shouldBe false
      EnvironmentSetting.PROXY.shadowedBy("proxy") shouldBe true
      EnvironmentSetting.PROXY.shadowedBy("proxy.hostname") shouldBe false
    }
  }

  private companion object {
    // How a refused PROMETHEUS_PROXY_CERT's message begins
    const val CERT_REFUSED =
      "Invalid configuration: PROMETHEUS_PROXY_CERT, read by fromEnvironment() for agent.tls.trustCertCollectionPem"

    // Shaped like a certificate's body, so one shown in a message would show it
    const val SECRET = "S3cr3tC3rtMat3rialAAAABBBBCCCCDDDD"
    const val BAD_CERT = "-----BEGIN CERTIFICATE-----\n$SECRET\n-----END CERTIFICATE-----\n"

    // A class a Netty at the wrong version lacks
    const val MISSING_CLASS = "io/netty/handler/ssl/SslContextBuilder"
  }
}
