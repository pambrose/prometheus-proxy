package io.prometheus.common

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory

// Runs [block] and returns the events that [T]'s logger emitted meanwhile; see the [loggerName] overload.
internal inline fun <reified T : Any> captureLogs(
  level: Level? = null,
  block: () -> Unit,
): List<ILoggingEvent> = captureLogs(T::class.java.name, level, block)

// Runs [block] and returns the events [loggerName]'s logger emitted meanwhile, including its children's:
// capturing "io.prometheus.proxy" sees every proxy logger at once. [level], when given, overrides that logger's
// level for the duration -- needed to see DEBUG events under the default INFO configuration. The appender and the
// previous level are restored even when [block] throws. Inline, so [block] may suspend when the caller does.
internal inline fun captureLogs(
  loggerName: String,
  level: Level? = null,
  block: () -> Unit,
): List<ILoggingEvent> = watchLogs(loggerName, level) { block() }

// captureLogs, with [block] given the events logged so far, so it can wait for a line logged on another thread, such as
// a server's call log, which is written after the client has its response. Each call of events() copies them under the
// appender's lock, which Logback appends under, since the appender's list is a plain ArrayList.
internal inline fun watchLogs(
  loggerName: String,
  level: Level? = null,
  block: (events: () -> List<ILoggingEvent>) -> Unit,
): List<ILoggingEvent> {
  val logbackLogger = LoggerFactory.getLogger(loggerName) as Logger
  val previousLevel = logbackLogger.level
  val appender = ListAppender<ILoggingEvent>().apply { start() }
  level?.let { logbackLogger.level = it }
  logbackLogger.addAppender(appender)
  try {
    block { synchronized(appender) { appender.list.toList() } }
  } finally {
    logbackLogger.detachAppender(appender)
    appender.stop()
    logbackLogger.level = previousLevel
  }
  return appender.list.toList()
}

// The levels of the events whose message holds [text], in the order they were logged.
internal fun List<ILoggingEvent>.levelsOf(text: String): List<Level> =
  filter { text in it.formattedMessage }.map { it.level }

// Runs [block] with the root and io.prometheus loggers, whose levels a logLevel sets JVM-wide, and puts their levels
// back afterwards, even when it throws, so a level a spec sets doesn't change what later specs in the JVM capture.
internal inline fun withLogLevelsRestored(block: (root: Logger, project: Logger) -> Unit) {
  val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
  val project = LoggerFactory.getLogger(Utils.PROJECT_LOGGER_NAME) as Logger
  val (rootLevel, projectLevel) = root.level to project.level
  try {
    block(root, project)
  } finally {
    root.level = rootLevel
    project.level = projectLevel
  }
}
