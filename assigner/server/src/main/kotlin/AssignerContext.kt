package org.jetbrains.ifed.assigner.service

import org.jetbrains.ifed.assigner.core.AssignerCoreV1Context
import org.jetbrains.ifed.assigner.core.AssignerCoreV2Context
import org.slf4j.LoggerFactory

data class AssignerContext(
  val temporalEndpoint: String,
  val port: Int = 0,
  val tlsCertPath: String? = null,
  val tlsKeyPath: String? = null,
  val tlsCaPath: String? = null,
  val protocolV1: AssignerCoreV1Context? = null,
  val protocolV2: AssignerCoreV2Context,
) {
  init {
    LoggerFactory.getLogger(AssignerContext::class.java).info("Initializing...")
  }
}
