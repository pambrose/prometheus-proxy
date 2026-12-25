@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.misc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.string.shouldContain
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

// Test runs in two checkouts on one machine bind the same fixed ports, so each Test task holds a lock the checkouts
// share while it runs (TestRunLocks in build.gradle.kts). The Gradle process holds it, so this JVM finds it taken, as
// another checkout's run would.
class TestRunLocksTest : StringSpec() {
  init {
    "a test run should hold the locks that keep another checkout's from running beside it" {
      val lockFiles = System.getProperty("testRunLocks").orEmpty().split(File.pathSeparator).filter { it.isNotEmpty() }
      withClue("The locks the build took, which only a run through Gradle has") { lockFiles.shouldNotBeEmpty() }

      lockFiles.forEach { path ->
        withClue(path) {
          FileChannel.open(File(path).toPath(), READ, WRITE).use { it.tryLock(LOCKED_BYTE, 1, false).shouldBeNull() }
          // What a run that waits for this one shows
          File(path).readText() shouldContain "in ${File("").absolutePath} (Gradle pid "
        }
      }
    }
  }

  companion object {
    // TestRunLocks' LOCKED_BYTE
    private const val LOCKED_BYTE = Long.MAX_VALUE - 1
  }
}
