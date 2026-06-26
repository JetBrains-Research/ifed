package org.jetbrains.ifed.engine.api.common

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExecutionEngineTypeTest {

  @Test
  fun `enum contains all expected engine types including PYTORCH`() {
    val names = ExecutionEngineType.entries.map { it.name }
    assertEquals(4, names.size)
    assertTrue("UNKNOWN" in names)
    assertTrue("TFF" in names)
    assertTrue("KOTLIN" in names)
    assertTrue("PYTORCH" in names)
  }
}
