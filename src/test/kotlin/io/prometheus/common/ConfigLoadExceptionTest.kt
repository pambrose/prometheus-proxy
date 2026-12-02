@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs

// ConfigLoadException is public API: embedded hosts catch it. These cover both of its constructors.
class ConfigLoadExceptionTest : StringSpec() {
  init {
    "a message-only ConfigLoadException should carry its message and no cause" {
      val e = ConfigLoadException("Unable to load configuration from 'agent.conf'")

      e.message shouldBe "Unable to load configuration from 'agent.conf'"
      e.cause.shouldBeNull()
    }

    "a ConfigLoadException should keep the cause it was given" {
      val cause = IllegalStateException("parse error")

      ConfigLoadException("Unable to load configuration", cause).cause shouldBeSameInstanceAs cause
    }
  }
}
