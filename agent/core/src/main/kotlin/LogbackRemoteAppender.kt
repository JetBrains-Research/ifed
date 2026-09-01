package org.jetbrains.ifed.agent.core

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase

/**
 * Logback adapter over [RemoteLogSink]. This is the only file that may name `ch.qos.logback` types:
 * callers must select the adapter without resolving them, because logback is absent on some hosts
 * (notably the IntelliJ platform, which binds SLF4J to `java.util.logging`).
 */
class LogbackRemoteAppender(
  private val sink: RemoteLogSink,
) : AppenderBase<ILoggingEvent>() {

  override fun start() {
    sink.start()
    super.start()
  }

  override fun append(event: ILoggingEvent) {
    sink.submit(
      millis = event.timeStamp,
      level = event.level.toString(),
      logger = event.loggerName,
      message = event.formattedMessage,
      // Logback renders throwables through the encoder, not the message: keep the entry as it was.
      thrown = null,
      mdc = event.mdcPropertyMap,
    )
  }

  override fun stop() {
    sink.stop()
    super.stop()
  }

  companion object {
    /**
     * Installs a remote appender on [root], which must be a `ch.qos.logback.classic.Logger`, and returns
     * the handle that removes it again. Typed as [Any] on purpose: the caller must be able to hand over a
     * logger it never resolved logback for.
     */
    fun install(root: Any, sink: RemoteLogSink, levelName: String): AutoCloseable {
      val rootLogger = root as ch.qos.logback.classic.Logger
      val logbackLevel = ch.qos.logback.classic.Level.toLevel(levelName, ch.qos.logback.classic.Level.INFO)

      // Lower org.jetbrains.ifed logger to match forwarding level, cap its console appenders
      val context = rootLogger.loggerContext
      val ifedLogger = context.getLogger("org.jetbrains.ifed")
      val currentLevel = ifedLogger.level ?: ifedLogger.effectiveLevel
      if (!logbackLevel.isGreaterOrEqual(currentLevel)) {
        ifedLogger.iteratorForAppenders().forEach { existingAppender ->
          val consoleFilter = ch.qos.logback.classic.filter.ThresholdFilter()
          consoleFilter.setLevel(currentLevel.toString())
          consoleFilter.context = context
          consoleFilter.start()
          existingAppender.addFilter(consoleFilter)
        }
        ifedLogger.level = logbackLevel
      }

      val appender = LogbackRemoteAppender(sink)
      appender.context = context
      val filter = ch.qos.logback.classic.filter.ThresholdFilter()
      filter.setLevel(logbackLevel.toString())
      filter.start()
      appender.addFilter(filter)

      appender.start()
      rootLogger.addAppender(appender)
      return AutoCloseable {
        rootLogger.detachAppender(appender)
        appender.stop()
      }
    }
  }
}
