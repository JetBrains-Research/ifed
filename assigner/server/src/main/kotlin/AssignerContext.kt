package org.jetbrains.ifed.assigner.service

import org.jetbrains.ifed.assigner.core.AssignerCoreContext
import org.slf4j.LoggerFactory

data class AssignerContext(
  val temporalEndpoint: String,
  val port: Int = 0,
  val tlsCertPath: String? = null,
  val tlsKeyPath: String? = null,
  val tlsCaPath: String? = null,
  val coreContext: AssignerCoreContext,
) {
  init {
    LoggerFactory.getLogger(AssignerContext::class.java).info("Initializing...")
  }
}
