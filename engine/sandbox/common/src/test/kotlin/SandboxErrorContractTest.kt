package org.jetbrains.ifed.engine.sandbox.common

import org.jetbrains.ifed.common.std.SandboxError
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class SandboxErrorContractTest {

  private fun thrown(e: Exception): Exception = try {
    throw e
  } catch (caught: Exception) {
    caught
  }

  // The producer appends " at <file>:<line>" whenever a non-ifed frame is on the stack — here the
  // test harness supplies one — so the message is asserted by prefix, the way every consumer reads it.
  @ParameterizedTest(name = "{1}: {2}")
  @MethodSource("cases")
  fun `producer text round-trips through the parser`(
    original: Exception,
    typeName: String,
    message: String,
    liveness: Boolean
  ) {
    val wrapped = RuntimeException("${SandboxError.WORKER_EXEC_PREFIX}${extractErrorMessage(thrown(original))}")

    val inner = requireNotNull(SandboxError.parse(wrapped))
    assertEquals(typeName, inner.typeName)
    assertTrue(inner.message.startsWith(message), "message was '${inner.message}'")
    assertEquals(liveness, SandboxError.isWorkerLivenessMessage(inner.message))
  }

  companion object {
    private const val DEAD_POOL = "All workers are dead, giving up after 3 retries"

    @JvmStatic
    fun cases() = listOf(
      Arguments.of(IllegalArgumentException("bad plan"), "IllegalArgumentException", "bad plan", false),
      Arguments.of(IllegalStateException(DEAD_POOL), "IllegalStateException", DEAD_POOL, true),
    )
  }
}
