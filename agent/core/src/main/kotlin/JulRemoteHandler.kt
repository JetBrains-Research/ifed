package org.jetbrains.ifed.agent.core

import org.slf4j.MDC
import java.text.MessageFormat
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * `java.util.logging` adapter over [RemoteLogSink], for hosts where SLF4J is bound to JUL (the IntelliJ
 * platform) rather than logback. Depends on the JDK only.
 *
 * MDC still works there: slf4j-jdk14 installs a `BasicMDCAdapter`, so the keys
 * [RemoteLogSink.MDC_AGENT_ID] and friends set by `AgentRuntime` are readable on the publishing thread.
 */
class JulRemoteHandler(
  private val sink: RemoteLogSink,
) : Handler() {

  private var attachedTo: Logger? = null
  private var previousLoggerLevel: Level? = null
  private var levelRaised = false

  @Synchronized
  override fun publish(record: LogRecord) {
    if (!isLoggable(record)) return
    sink.submit(
      millis = record.millis,
      level = slf4jLevelName(record.level),
      logger = record.loggerName,
      message = formatMessage(record),
      thrown = record.thrown,
      mdc = MDC.getCopyOfContextMap() ?: emptyMap(),
    )
  }

  override fun flush() {
    // Sending is asynchronous and best-effort; there is nothing to push synchronously.
  }

  @Synchronized
  override fun close() {
    attachedTo?.let { logger ->
      logger.removeHandler(this)
      if (levelRaised && logger.level == level) logger.level = previousLoggerLevel
    }
    attachedTo = null
    levelRaised = false
    level = Level.OFF
    sink.stop()
  }

  /** slf4j-jdk14 pre-formats messages, so this is normally a no-op; plain JUL callers may pass parameters. */
  private fun formatMessage(record: LogRecord): String {
    val message = record.message ?: return ""
    val parameters = record.parameters
    if (parameters.isNullOrEmpty() || !message.contains('{')) return message
    return try {
      MessageFormat.format(message, *parameters)
    } catch (_: IllegalArgumentException) {
      message
    }
  }

  companion object {
    /**
     * Attaches a handler to [loggerName] — not to the root logger, which would forward the host's own
     * logging as well. JUL gates records by the logger's effective level before handlers run, so the
     * logger level is raised to match [levelName] when it is coarser; [close] restores it.
     */
    fun install(loggerName: String, sink: RemoteLogSink, levelName: String): JulRemoteHandler {
      val level = julLevel(levelName)
      val logger = Logger.getLogger(loggerName)
      val handler = JulRemoteHandler(sink)
      handler.level = level
      handler.attachedTo = logger

      // effectiveLevel: JUL walks up to the first ancestor with an explicit level (the IDE's root is INFO).
      val effective = generateSequence(logger) { it.parent }.mapNotNull { it.level }.firstOrNull() ?: Level.INFO
      if (level.intValue() < effective.intValue()) {
        handler.previousLoggerLevel = logger.level
        handler.levelRaised = true
        logger.level = level
      }

      sink.start()
      logger.addHandler(handler)
      return handler
    }

    /** SLF4J/logback level name -> JUL level, mirroring the slf4j-jdk14 binding's own mapping. */
    fun julLevel(levelName: String): Level = when (levelName.trim().uppercase()) {
      "ERROR" -> Level.SEVERE
      "WARN", "WARNING" -> Level.WARNING
      "INFO" -> Level.INFO
      "DEBUG" -> Level.FINE
      "TRACE" -> Level.FINEST
      "ALL" -> Level.ALL
      "OFF" -> Level.OFF
      else -> Level.INFO
    }

    /** JUL level -> SLF4J level name, by threshold so custom levels land on the nearest standard one. */
    fun slf4jLevelName(level: Level): String = when {
      level.intValue() >= Level.SEVERE.intValue() -> "ERROR"
      level.intValue() >= Level.WARNING.intValue() -> "WARN"
      level.intValue() >= Level.INFO.intValue() -> "INFO"
      level.intValue() >= Level.FINE.intValue() -> "DEBUG"
      else -> "TRACE"
    }
  }
}
