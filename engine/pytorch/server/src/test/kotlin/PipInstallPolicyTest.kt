package org.jetbrains.ifed.engine.pytorch.server

import org.jetbrains.ifed.engine.pytorch.common.Pyproject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PipInstallPolicyTest {

  @Test
  fun `default allow-list includes pypi and jetbrains fed`() {
    assertTrue(PipInstallPolicy.DEFAULT_ALLOWED_INDEXES.contains(Pyproject.PYPI_INDEX))
    assertTrue(PipInstallPolicy.DEFAULT_ALLOWED_INDEXES.contains(PipInstallPolicy.JETBRAINS_FED_INDEX))
  }

  @Test
  fun `fromEnv falls back to default allow-list`() {
    val policy = PipInstallPolicy.fromEnv(timeoutSecs = 120L)
    assertEquals(120L, policy.timeoutSecs)
    assertEquals(PipInstallPolicy.DEFAULT_ALLOWED_INDEXES, policy.allowedIndexUrls)
  }
}
