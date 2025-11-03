package org.jetbrains.ifed.assigner.service

import org.slf4j.LoggerFactory

data class AssignerContext(
    val temporalEndpoint: String,
    val port: Int = 0,
) {
    init {
        LoggerFactory.getLogger(AssignerContext::class.java).info("Initializing...")
    }
}