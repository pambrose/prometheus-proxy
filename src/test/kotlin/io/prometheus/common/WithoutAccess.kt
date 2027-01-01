@file:Suppress("UndocumentedPublicFunction")

package io.prometheus.common

import java.io.File

// Runs [block] with this file or directory closed to everyone, or not at all as root, which opens any file, so the case
// can't arise for it. Its owner's access is back afterward.
inline fun File.withoutAccess(block: () -> Unit) {
  val isDirectory = isDirectory
  setReadable(false, false)
  setExecutable(false, false)
  try {
    if (!canRead()) block()
  } finally {
    setReadable(true, true)
    setExecutable(isDirectory, true)
  }
}
