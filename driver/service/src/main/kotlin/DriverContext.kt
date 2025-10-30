package org.jetbrains.ifed.driver.service

data class DriverContext(
    val temporalEndpoint: String,
    val port: Int = 0,
) {
    companion object
}