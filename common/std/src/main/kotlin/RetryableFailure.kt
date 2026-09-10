package org.jetbrains.ifed.common.std

import java.io.IOException

/** A failure that knows whether repeating the same call could succeed. */
interface RetryableFailure {
  val transient: Boolean
}

private const val MAX_CAUSE_DEPTH = 8 // cycle-safety cap; real wrapper chains are 2-4 deep

/** Storage-level retry verdict: a failure's own marker wins, otherwise any I/O frame is a blip. */
fun isTransientFailure(e: Throwable): Boolean =
  generateSequence(e) { it.cause }.take(MAX_CAUSE_DEPTH).any {
    when (it) {
      is RetryableFailure -> it.transient
      is IOException -> true
      else -> false
    }
  }
