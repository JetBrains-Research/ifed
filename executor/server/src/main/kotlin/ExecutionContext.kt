package org.jetbrains.ifed.executor.service

import org.jetbrains.ifed.executor.core.ExecutionEngineContext
import org.slf4j.LoggerFactory

data class ExecutionContext(
  val temporalEndpoint: String,
  val port: Int = 0,
  val engine: ExecutionEngineContext = ExecutionEngineContext()
) {
  init {
    LoggerFactory.getLogger(ExecutionContext::class.java).info("Initializing...")
  }
}
