/*
 * Copyright © 2026 Paul Ambrose
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.prometheus.common

import ch.qos.logback.classic.Level
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.slf4j.bridge.SLF4JBridgeHandler
import java.util.logging.ConsoleHandler
import java.util.logging.Handler
import java.util.logging.Logger as JulLogger

// The fat JARs' launchers send java.util.logging, which gRPC logs through, to Logback with routeJulToSlf4j.
class JulToSlf4jTest : StringSpec() {
  // Runs block with the JVM-wide java.util.logging root logger's handlers set to handlers, as a JVM starts with its
  // console handler, then puts back the ones it found.
  private inline fun withJulRootHandlers(
    vararg handlers: Handler,
    block: () -> Unit,
  ) {
    val root = JulLogger.getLogger("")
    val previous = root.handlers.toList()
    previous.forEach { root.removeHandler(it) }
    handlers.forEach { root.addHandler(it) }
    try {
      block()
    } finally {
      root.handlers.forEach { root.removeHandler(it) }
      previous.forEach { root.addHandler(it) }
    }
  }

  init {
    // gRPC logs through java.util.logging, whose console handler printed its lines to stderr in a format of its own
    "routeJulToSlf4j should send java.util.logging's records to Logback in place of its console handler" {
      withJulRootHandlers(ConsoleHandler()) {
        routeJulToSlf4j()
        val logged =
          captureLogs("io.grpc.netty.Test") { JulLogger.getLogger("io.grpc.netty.Test").warning("Transport failed") }

        logged.map { it.level to it.formattedMessage } shouldBe listOf(Level.WARN to "Transport failed")
        JulLogger.getLogger("").handlers.filterIsInstance<ConsoleHandler>().shouldBeEmpty()
      }
    }

    "routeJulToSlf4j should install the bridge once when called again" {
      withJulRootHandlers(ConsoleHandler()) {
        routeJulToSlf4j()
        routeJulToSlf4j()

        JulLogger.getLogger("").handlers.count { it is SLF4JBridgeHandler } shouldBe 1
      }
    }
  }
}
