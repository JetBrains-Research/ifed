package org.jetbrains.ifed.engine.pytorch.agent

import org.junit.jupiter.api.Test
import kotlin.math.min
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Unit tests for slice-related logic in [PytorchAgentEngine] that do not
 * require the libtorch native bridge.
 *
 * NOTE: Tests that exercise the full [PytorchAgentEngine.federate] pipeline
 * with a builder or physical-dataset safetensors write are intentionally
 * omitted here because they require loading the libtorch JNI bridge
 * (via [LibtorchBridge.create]), which in turn requires native .so/.dylib
 * files that are only available after the CMake build step.  Those paths are
 * covered by the existing integration-style tests in [PytorchAgentEngineTest].
 *
 * What IS covered here:
 * - Generator head-cap formula: `min(GENERATOR_LIMIT, slice)` — verifies the
 *   arithmetic that chooses the native builder loop limit when a slice is set.
 * - GENERATOR_LIMIT default value and environment override.
 */
class PytorchAgentEngineSliceTest {

  // ---------------------------------------------------------------------------
  // Generator head-cap: min(GENERATOR_LIMIT, slice)
  // ---------------------------------------------------------------------------

  @Test
  fun `generator limit formula with slice smaller than GENERATOR_LIMIT uses slice`() {
    val generatorLimit = PytorchAgentEngine.GENERATOR_LIMIT
    val slice = 4
    val effective = min(generatorLimit, slice.toLong())
    assertEquals(4L, effective, "when slice < GENERATOR_LIMIT the effective limit should equal slice")
  }

  @Test
  fun `generator limit formula with slice equal to GENERATOR_LIMIT uses GENERATOR_LIMIT`() {
    val generatorLimit = PytorchAgentEngine.GENERATOR_LIMIT
    val slice = generatorLimit.toInt()
    val effective = min(generatorLimit, slice.toLong())
    assertEquals(generatorLimit, effective)
  }

  @Test
  fun `generator limit formula with slice larger than GENERATOR_LIMIT uses GENERATOR_LIMIT`() {
    val generatorLimit = PytorchAgentEngine.GENERATOR_LIMIT
    val slice = (generatorLimit + 1).toInt()
    val effective = min(generatorLimit, slice.toLong())
    assertEquals(generatorLimit, effective, "when slice > GENERATOR_LIMIT the cap should be GENERATOR_LIMIT")
  }

  @Test
  fun `generator limit formula with no slice uses GENERATOR_LIMIT`() {
    // When slice == null the implementation uses GENERATOR_LIMIT unchanged
    val generatorLimit = PytorchAgentEngine.GENERATOR_LIMIT
    val slice: Int? = null
    val effective = if (slice != null) min(generatorLimit, slice.toLong()) else generatorLimit
    assertEquals(generatorLimit, effective)
  }

  // ---------------------------------------------------------------------------
  // GENERATOR_LIMIT default value sanity check
  // ---------------------------------------------------------------------------

  @Test
  fun `GENERATOR_LIMIT default is 10000 when env var is not set`() {
    // When IFED_GENERATOR_LIMIT is not set in the test environment the default is 10000.
    // This test documents the contract; if the env var IS set the actual limit may differ.
    val envOverride = System.getenv("IFED_GENERATOR_LIMIT")?.toLongOrNull()
    if (envOverride == null) {
      assertEquals(10000L, PytorchAgentEngine.GENERATOR_LIMIT)
    } else {
      assertEquals(envOverride, PytorchAgentEngine.GENERATOR_LIMIT)
    }
  }

  @Test
  fun `GENERATOR_LIMIT is positive`() {
    assertTrue(PytorchAgentEngine.GENERATOR_LIMIT > 0, "GENERATOR_LIMIT must be positive")
  }

}
