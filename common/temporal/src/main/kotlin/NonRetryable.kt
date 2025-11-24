package org.jetbrains.ifed.common.temporal

import io.temporal.failure.ApplicationFailure

fun nonRetryable(e: Exception): ApplicationFailure = ApplicationFailure.newNonRetryableFailure(
  e.message, e::class.java.name, e.cause
)
