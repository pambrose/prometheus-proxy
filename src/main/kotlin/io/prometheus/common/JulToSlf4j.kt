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

import org.slf4j.bridge.SLF4JBridgeHandler

/**
 * Sends what java.util.logging logs to SLF4J in place of its console handler, so the standalone proxy's and agent's
 * gRPC lines (gRPC logs through java.util.logging) come out through Logback, in its format and at the levels its
 * config sets, where they went to stderr in java.util.logging's own two-line format. Only the fat JARs' launchers
 * call it: an app that embeds the agent sets up its own JVM's java.util.logging. A second call changes nothing.
 */
internal fun routeJulToSlf4j() {
  if (!SLF4JBridgeHandler.isInstalled()) {
    SLF4JBridgeHandler.removeHandlersForRootLogger()
    SLF4JBridgeHandler.install()
  }
}
