package org.jetbrains.ifed.executor.service

import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.executor.core.ServerEngineContext
import org.slf4j.LoggerFactory

data class ExecutorContext(
  val temporalEndpoint: String,
  val engine: ServerEngineContext,
  val port: Int = 0,
  val tls: TlsContext = TlsContext(),
) {
  init {
    LoggerFactory.getLogger(ExecutorContext::class.java).info("Initializing...")
  }
}
