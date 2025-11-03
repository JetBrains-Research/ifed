package org.jetbrains.ifed.assigner.service

import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.requireEnv

fun main() {
    val ctx = AssignerContext(
        temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
        port = requireEnv("PORT").toInt(),
    )

    AssignerService(ctx).use {
        it.start()
        awaitTermSignal()
    }
}