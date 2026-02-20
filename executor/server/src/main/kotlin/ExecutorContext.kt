package org.jetbrains.ifed.executor.service

import org.jetbrains.ifed.common.worker.TlsContext
import org.slf4j.LoggerFactory
import java.nio.file.Path

data class ExecutorContext(
  val temporalEndpoint: String,
  val batchSize: Int,
  val workerCount: Int,
  val memoryLimitMb: Int,
  val cpuLimit: Int,
  val tmpDir: Path,
  val port: Int = 0,
  val tls: TlsContext = TlsContext(),
) {
  init {
    LoggerFactory.getLogger(ExecutorContext::class.java).info("Initializing...")
  }
}
