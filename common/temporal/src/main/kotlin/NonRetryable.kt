package org.jetbrains.ifed.common.temporal

import io.temporal.failure.ApplicationFailure
import java.lang.reflect.InvocationTargetException

private fun nonRetryable(e: Throwable): ApplicationFailure {
  val failure = ApplicationFailure.newNonRetryableFailure(
    e.message, e::class.java.name, e
  )
  // Preserve the original exception's stack trace
  failure.setStackTrace(e.stackTrace)
  return failure
}

fun nonRetryableIfPermanent(e: Exception): Nothing {
  val actual = unwrapReflection(e)
  if (Retryability.isTransient(actual)) throw actual
  throw nonRetryable(actual)
}

// Reflective plan invocation wraps every plan error, and the wrapper's own message is null.
private fun unwrapReflection(e: Throwable): Throwable {
  var cur = e
  while (cur is InvocationTargetException) {
    cur = cur.cause ?: return cur
  }
  return cur
}
