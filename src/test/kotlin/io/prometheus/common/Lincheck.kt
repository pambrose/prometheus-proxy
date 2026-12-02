package io.prometheus.common

import io.kotest.core.Tag

// Lincheck concurrency specs: minutes of interleaving exploration, so the default test run excludes them (the
// kotest.tags default in build.gradle.kts). Run them with `make lincheck-tests`.
object Lincheck : Tag()
