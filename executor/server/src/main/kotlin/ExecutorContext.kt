package org.jetbrains.ifed.executor.service

import org.jetbrains.ifed.executor.core.ServerEngineContext
import org.slf4j.LoggerFactory

data class ExecutorContext(
  val temporalEndpoint: String,
  val engine: ServerEngineContext,
  val port: Int = 0,
  val tlsCertPath: String? = null,
  val tlsKeyPath: String? = null,
  val tlsCaPath: String? = null,
) {
  init {
    LoggerFactory.getLogger(ExecutorContext::class.java).info("Initializing...")
  }
}
