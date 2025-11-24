package org.jetbrains.ifed.executor.service

import org.jetbrains.ifed.executor.core.ExecutionEngineContext
import org.slf4j.LoggerFactory

data class ExecutorContext(
  val temporalEndpoint: String,
  val engine: ExecutionEngineContext,
  val port: Int = 0,
) {
  init {
    LoggerFactory.getLogger(ExecutorContext::class.java).info("Initializing...")
  }
}
