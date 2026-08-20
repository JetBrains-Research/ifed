package org.jetbrains.ifed.assigner.client

import io.ktor.http.*
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val log = LoggerFactory.getLogger("org.jetbrains.ifed.assigner.client.Retry")

/**
 * Retries [operation] with exponential backoff and reports an exhausted budget as
 * [AssignerUnavailableException], so a caller can tell a retried outage from a logic error by type.
 * [onUnauthorized] runs on a 401 so the caller can drop the rejected session token before the next attempt.
 */
internal suspend fun <T> retryWithBackoff(
  maxRetries: Int = 5,
  initialDelay: Duration = 1.seconds,
  maxDelay: Duration = 30.seconds,
  onUnauthorized: suspend () -> Unit,
  operation: suspend () -> T,
): T {
  var currentDelay = initialDelay
  var lastException: Exception? = null

  repeat(maxRetries) { attempt ->
    try {
      return operation()
    } catch (e: CancellationException) {
      // The caller cancelled us — the load-aware scheduler cancels the in-flight long-poll on every
      // load spike. That is not a connection failure: reporting it as one, and claiming a retry the
      // cancelled scope will never run, makes normal load-yielding look like network trouble.
      throw e
    } catch (e: Exception) {
      lastException = e
      // A 401 means the session token was rejected (e.g. expired between refreshes); drop it so
      // the next attempt re-mints a fresh one from the refresh/id token.
      if (e is AssignerClientException && e.status == HttpStatusCode.Unauthorized) onUnauthorized()
      if (attempt < maxRetries - 1) {
        log.warn("Connection attempt ${attempt + 1} failed: ${describe(e)}. Retrying in $currentDelay...")
        delay(currentDelay)
        currentDelay = minOf(currentDelay * 2, maxDelay)
      } else {
        // the stack travels with the thrown exception, so the caller decides how loudly to report it
        log.warn("Connection attempt ${attempt + 1} failed: ${describe(e)}. Giving up.")
      }
    }
  }

  throw AssignerUnavailableException(maxRetries, lastException ?: IllegalStateException("no attempt was made"))
}

/**
 * Names the failure well enough to skip its stack: the callers report an outage as a plain warning, and a
 * connect failure often carries no message at all (`UnresolvedAddressException`), which alone reads as "null".
 */
internal fun describe(e: Throwable): String =
  e.message?.takeIf { it.isNotBlank() }?.let { "${e::class.simpleName}: $it" } ?: (e::class.simpleName ?: "failure")
