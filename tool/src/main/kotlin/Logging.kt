package org.jetbrains.ifed.tool

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.ConsoleAppender
import org.slf4j.LoggerFactory

fun configureStdoutLogging(debug: Boolean) {
  val ctx = LoggerFactory.getILoggerFactory() as LoggerContext

  val encoder = PatternLayoutEncoder().apply {
    context = ctx
    pattern = "%d{HH:mm:ss.SSS} %-5level %logger{36} - %msg%n"
    start()
  }

  val consoleAppender = ConsoleAppender<ILoggingEvent>().apply {
    context = ctx
    name = "STDOUT"
    this.encoder = encoder
    start()
  }

  val level = if (debug) Level.DEBUG else Level.INFO
  ctx.getLogger("org.jetbrains.ifed").apply {
    this.level = level
    addAppender(consoleAppender)
  }
}
