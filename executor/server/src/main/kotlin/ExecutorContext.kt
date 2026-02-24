package org.jetbrains.ifed.executor.service

import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineConfig
import org.slf4j.LoggerFactory
import java.nio.file.Path

data class ExecutorContext(
  val temporalEndpoint: String,
  val sandbox: SandboxServerEngineConfig,
  val tmpDir: Path,
  val port: Int = 0,
  val tls: TlsContext = TlsContext(),
) {
  init {
    LoggerFactory.getLogger(ExecutorContext::class.java).info("Initializing...")
  }
}
