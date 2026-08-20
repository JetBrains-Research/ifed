package org.jetbrains.ifed.assigner.client

import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds

class RetryTest {
  private val noRefresh: suspend () -> Unit = {}

  @Test fun `an exhausted budget is reported as AssignerUnavailableException carrying the last failure`() = runTest {
    val last = IOException("connect timed out")
    var attempts = 0
    val e = assertFailsWith<AssignerUnavailableException> {
      retryWithBackoff(maxRetries = 3, initialDelay = 1.milliseconds, onUnauthorized = noRefresh) {
        attempts++
        throw last
      }
    }
    assertEquals(3, attempts)
    assertEquals(3, e.attempts)
    assertSame(last, e.cause)
  }

  @Test fun `a later attempt that succeeds returns its value`() = runTest {
    var attempts = 0
    val result = retryWithBackoff(maxRetries = 3, initialDelay = 1.milliseconds, onUnauthorized = noRefresh) {
      if (++attempts < 3) throw IOException("flaky") else "ok"
    }
    assertEquals("ok", result)
    assertEquals(3, attempts)
  }

  @Test fun `cancellation is propagated without spending the budget`() = runTest {
    var attempts = 0
    assertFailsWith<CancellationException> {
      retryWithBackoff(maxRetries = 3, initialDelay = 1.milliseconds, onUnauthorized = noRefresh) {
        attempts++
        throw CancellationException("load spike")
      }
    }
    assertEquals(1, attempts)
  }

  @Test fun `a 401 drops the session token before the next attempt`() = runTest {
    var refreshes = 0
    var attempts = 0
    val result = retryWithBackoff(
      maxRetries = 3,
      initialDelay = 1.milliseconds,
      onUnauthorized = { refreshes++ },
    ) {
      if (++attempts == 1) throw AssignerClientException(HttpStatusCode.Unauthorized, "expired") else "ok"
    }
    assertEquals("ok", result)
    assertEquals(1, refreshes)
  }

  @Test fun `a non-401 failure does not touch the session token`() = runTest {
    var refreshes = 0
    assertFailsWith<AssignerUnavailableException> {
      retryWithBackoff(maxRetries = 2, initialDelay = 1.milliseconds, onUnauthorized = { refreshes++ }) {
        throw AssignerClientException(HttpStatusCode.ServiceUnavailable, "down")
      }
    }
    assertEquals(0, refreshes)
  }
}
