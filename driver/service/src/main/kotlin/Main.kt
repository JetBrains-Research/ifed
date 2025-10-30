package org.jetbrains.ifed.driver.service

import org.jetbrains.ifed.common.std.Term
import org.jetbrains.ifed.common.std.requireEnv
import org.slf4j.LoggerFactory

private fun DriverContext.Companion.fromEnv() = DriverContext(
    temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
)

fun main() {
    LoggerFactory.getLogger("DriverMain").info("Starting Driver")
    val ctx = DriverContext.fromEnv()
    val term = Term()
    DriverService(ctx).use {
        it.start()
        term.await()
    }
}
