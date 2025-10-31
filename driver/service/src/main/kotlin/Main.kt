package org.jetbrains.ifed.driver.service

import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.requireEnv

// todo: write server tests after assigner
fun main() {
    val ctx = DriverContext(
        temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
        port = requireEnv("PORT").toInt(),
    )

    DriverService(ctx).use {
        it.start()
        awaitTermSignal()
    }
}
