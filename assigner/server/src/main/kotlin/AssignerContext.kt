package org.jetbrains.ifed.assigner.service

import org.jetbrains.ifed.assigner.core.AssignerCoreContext
import org.jetbrains.ifed.common.worker.TlsContext
import org.slf4j.LoggerFactory

data class AssignerContext(
  val temporalEndpoint: String,
  val port: Int = 0,
  val tls: TlsContext = TlsContext(),
  val coreContext: AssignerCoreContext,
) {
  init {
    LoggerFactory.getLogger(AssignerContext::class.java).info("Initializing...")
  }
}
