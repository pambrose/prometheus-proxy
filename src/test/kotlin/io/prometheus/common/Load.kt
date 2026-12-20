package io.prometheus.common

import io.kotest.core.Tag

// The load harness (io.prometheus.load.LoadHarnessTest): minutes of sustained load on a proxy and agent farms in
// processes of their own, so the default test run excludes it (the kotest.tags default in build.gradle.kts). Run it
// with `make load-tests`.
object Load : Tag()
