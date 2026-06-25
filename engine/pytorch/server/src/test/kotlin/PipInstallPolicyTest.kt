package org.jetbrains.ifed.engine.pytorch.server

import org.jetbrains.ifed.engine.pytorch.common.Pyproject
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

@Tag("unit")
class PipInstallPolicyTest {

  @Test
  fun `default allow-list is pypi only`() {
    assertEquals(listOf(Pyproject.PYPI_INDEX), PipInstallPolicy.DEFAULT_ALLOWED_INDEXES)
  }

  @Test
  fun `fromEnv falls back to the given default`() {
    val policy = PipInstallPolicy.fromEnv(timeoutSecs = 120L)
    assertEquals(120L, policy.timeoutSecs)
    assertEquals(PipInstallPolicy.DEFAULT_ALLOWED_INDEXES, policy.allowedIndexUrls)
    val custom = listOf("https://pypi.org/simple/", "https://example.com/simple/")
    assertEquals(custom, PipInstallPolicy.fromEnv(timeoutSecs = 1L, default = custom).allowedIndexUrls)
  }
}
