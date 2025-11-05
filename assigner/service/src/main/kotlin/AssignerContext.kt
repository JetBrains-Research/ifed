package org.jetbrains.ifed.assigner.service

import org.jetbrains.ifed.assigner.core.FederatedProtocolContext
import org.slf4j.LoggerFactory

data class AssignerContext(
    val temporalEndpoint: String,
    val port: Int = 0,
    val protocol: FederatedProtocolContext,
) {
    init {
        LoggerFactory.getLogger(AssignerContext::class.java).info("Initializing...")
    }
}