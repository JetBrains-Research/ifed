package org.jetbrains.ifed.executor.service

import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.engine.factory.inproc.server.InprocServerEngineConfig
import org.slf4j.LoggerFactory
import java.nio.file.Path

data class ExecutorContext(
  val temporalEndpoint: String,
  val engine: InprocServerEngineConfig,
  val tmpDir: Path,
  val port: Int = 0,
  val tls: TlsContext = TlsContext(),
) {
  init {
    LoggerFactory.getLogger(ExecutorContext::class.java).info("Initializing...")
  }
}
