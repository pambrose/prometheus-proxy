package io.prometheus.common.dashboard

import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.minusAssign
import kotlin.concurrent.atomics.plusAssign

/**
 * The frames a dashboard session has waiting for its browser, bounded by their characters as well as their count, so a
 * page that stops reading holds a few frames at most, however large each is (December 4 audit, #2). Ktor's own buffer
 * can bound only a count, and 32 frames of a relayed agent's whole page took as many times its size.
 *
 * [offer] queues a frame while fewer than [maxFrames] wait and their characters stay within [maxChars], and always
 * when none waits, so a page's first frame, its whole page, goes whatever its size. [drain] writes them in order,
 * each counted until its write returns. A refused frame ends its session (see `DashboardServer.push`).
 *
 * [offer] is called by one caller at a time, under the session's push lock, and [drain] by its socket's writer: the
 * counts only fall between [offer]'s check and its add, so a check never lets past more than the bounds.
 */
internal class SessionOutbox(
  private val maxChars: Long = MAX_CHARS,
  private val maxFrames: Int = MAX_FRAMES,
) {
  private val frames = Channel<String>(Channel.UNLIMITED)
  private val queuedChars = AtomicLong(0L)
  private val queuedFrames = AtomicInt(0)

  /** How many frames wait, the one being written included. */
  val waiting: Int get() = queuedFrames.load()

  /** Queues [text] for the browser; false, queuing nothing, when the frames waiting leave no room, or it's closed. */
  fun offer(text: String): Boolean {
    if (!hasRoomFor(text)) return false
    queuedFrames += 1
    queuedChars += text.length.toLong()
    return frames.trySend(text).isSuccess.also { if (!it) taken(text) }
  }

  // Whether [text] fits: always when no frame waits, else while fewer than maxFrames wait and their characters with it
  // stay within maxChars.
  private fun hasRoomFor(text: String): Boolean {
    val count = queuedFrames.load()
    return when {
      count == 0 -> true
      count >= maxFrames -> false
      else -> queuedChars.load() + text.length <= maxChars
    }
  }

  /** Writes each frame with [write], in order, until cancelled, closed, or [write] throws. */
  suspend fun drain(write: suspend (String) -> Unit) {
    for (text in frames) {
      try {
        write(text)
      } finally {
        taken(text)
      }
    }
  }

  /** Refuses every later frame, and ends [drain] once it has written those queued. */
  fun close() {
    frames.close()
  }

  private fun taken(text: String) {
    queuedFrames -= 1
    queuedChars -= text.length.toLong()
  }

  companion object {
    /**
     * The characters a session's frames may hold while another waits: many times a reading page's pushes, which carry
     * only what changed, and a fraction of a stalled one's 32 whole pages.
     */
    const val MAX_CHARS: Long = 4L * 1024 * 1024

    /** The frames a session may have waiting. A reading browser takes each push long before the next. */
    const val MAX_FRAMES = 32
  }
}
