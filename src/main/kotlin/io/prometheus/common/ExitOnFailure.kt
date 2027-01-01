package io.prometheus.common

import com.google.common.util.concurrent.MoreExecutors.directExecutor
import com.google.common.util.concurrent.Service
import com.pambrose.common.dsl.GuavaDsl.serviceListener

/**
 * Ends the process with status 1, through [exit], once this service, a standalone proxy or agent, fails while it runs,
 * as a JVM `Error` has it do. The JVM otherwise ended with its last thread, and so with status 0, which systemd's
 * `Restart=on-failure` and Docker's `on-failure` policy take for a clean stop, and the process stayed down.
 *
 * Only the fat JARs' launchers call it, before the service starts: an app that runs a proxy or an agent goes on without
 * it. A start that fails is left to `main()`, which throws, and so ends with status 1 too, and a stop that fails to
 * what asked for the stop, as a signal, whose status the JVM gives.
 *
 * A service tells its listeners in the order they were added, on the thread that failed, once it has shut down. So this
 * one, added after the service's own, exits only when those have logged the failure. A `main()` that waited for the
 * service to end would wake up before them, and could exit first.
 */
internal fun Service.exitOnFailure(exit: (Int) -> Unit) {
  addListener(
    serviceListener { failed { from, _ -> if (from == Service.State.RUNNING) exit(1) } },
    directExecutor(),
  )
}
