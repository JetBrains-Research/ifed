package org.jetbrains.ifed.assigner.service

import org.jetbrains.ifed.assigner.core.FederatedProtocolV1Context
import org.jetbrains.ifed.assigner.core.FederatedProtocolV2Context
import org.slf4j.LoggerFactory

data class AssignerContext(
  val temporalEndpoint: String,
  val port: Int = 0,
  val protocolV1: FederatedProtocolV1Context,
  val protocolV2: FederatedProtocolV2Context,
) {
  init {
    LoggerFactory.getLogger(AssignerContext::class.java).info("Assigner service initialization")
  }
}
