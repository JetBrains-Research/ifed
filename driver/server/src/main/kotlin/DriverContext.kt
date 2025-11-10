package org.jetbrains.ifed.driver.service

import org.slf4j.LoggerFactory

data class DriverContext(
    val temporalEndpoint: String,
    val port: Int = 0,
) {
    init {
        LoggerFactory.getLogger(DriverContext::class.java).info("Initializing...")
    }
}