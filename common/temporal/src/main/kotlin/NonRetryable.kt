package org.jetbrains.ifed.common.temporal

import io.temporal.failure.ApplicationFailure
import java.io.IOException

fun nonRetryable(e: Exception): ApplicationFailure {
  val failure = ApplicationFailure.newNonRetryableFailure(
    e.message, e::class.java.name, e
  )
  // Preserve the original exception's stack trace
  failure.setStackTrace(e.stackTrace)
  return failure
}

fun nonRetryableIfPermanent(e: Exception): Nothing {
  if (e is IOException) throw e
  throw nonRetryable(e)
}
