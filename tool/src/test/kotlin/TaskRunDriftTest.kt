package org.jetbrains.ifed.tool

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Unit tests for the pure drift-comparison helper [computeDriftMessage].
 *
 * These tests need no Python subprocess and no HTTP server — they exercise only
 * the comparison logic extracted from [checkPytorchDrift].
 */
class TaskRunDriftTest {

  @TempDir
  lateinit var taskDir: Path

  // -------------------------------------------------------------------------
  // Happy path: no drift
  // -------------------------------------------------------------------------

  @Test
  fun `computeDriftMessage returns null when used set is empty`() {
    val result = computeDriftMessage(
      used = emptySet(),
      catalog = mapOf("torch" to "2.11.0"),
      taskDir = taskDir,
      serverAlias = "prod",
    )
    assertNull(result, "No drift expected for empty used set")
  }

  @Test
  fun `computeDriftMessage returns null when all used packages match catalog`() {
    val used = setOf(
      PlanDepsProbe.UsedPackage("torch", "2.11.0"),
      PlanDepsProbe.UsedPackage("safetensors", "0.7.0"),
    )
    val catalog = mapOf("torch" to "2.11.0", "safetensors" to "0.7.0")

    val result = computeDriftMessage(used, catalog, taskDir, "prod")

    assertNull(result, "No drift expected when all versions match catalog")
  }

  @Test
  fun `computeDriftMessage returns null when catalog has extra packages not used by plan`() {
    val used = setOf(PlanDepsProbe.UsedPackage("torch", "2.11.0"))
    val catalog = mapOf(
      "torch" to "2.11.0",
      "safetensors" to "0.7.0",   // not used by plan
      "numpy" to "2.0.0",          // not used by plan
    )

    val result = computeDriftMessage(used, catalog, taskDir, "prod")

    assertNull(result, "Unused catalog packages must not cause drift")
  }

  // -------------------------------------------------------------------------
  // Version mismatch
  // -------------------------------------------------------------------------

  @Test
  fun `computeDriftMessage is not null when used package version differs from catalog`() {
    val used = setOf(PlanDepsProbe.UsedPackage("torch", "2.10.0"))
    val catalog = mapOf("torch" to "2.11.0")

    val result = computeDriftMessage(used, catalog, taskDir, "prod")

    assertNotNull(result, "Expected a drift message for version mismatch")
  }

  @Test
  fun `computeDriftMessage includes local version and catalog version on mismatch`() {
    val used = setOf(PlanDepsProbe.UsedPackage("torch", "2.10.0"))
    val catalog = mapOf("torch" to "2.11.0")

    val result = computeDriftMessage(used, catalog, taskDir, "prod")!!

    assertContains(result, "2.10.0", message = "Drift message must show the local (used) version")
    assertContains(result, "2.11.0", message = "Drift message must show the catalog version")
  }

  @Test
  fun `computeDriftMessage includes the package name on mismatch`() {
    val used = setOf(PlanDepsProbe.UsedPackage("torch", "2.10.0"))
    val catalog = mapOf("torch" to "2.11.0")

    val result = computeDriftMessage(used, catalog, taskDir, "prod")!!

    assertContains(result, "torch", message = "Drift message must include the package name")
  }

  @Test
  fun `computeDriftMessage includes server alias on mismatch`() {
    val used = setOf(PlanDepsProbe.UsedPackage("torch", "2.10.0"))
    val catalog = mapOf("torch" to "2.11.0")

    val result = computeDriftMessage(used, catalog, taskDir, "stgn")!!

    assertContains(result, "stgn", message = "Drift message must include the server alias")
  }

  @Test
  fun `computeDriftMessage includes ifed task init suggestion on mismatch`() {
    val used = setOf(PlanDepsProbe.UsedPackage("torch", "2.10.0"))
    val catalog = mapOf("torch" to "2.11.0")

    val result = computeDriftMessage(used, catalog, taskDir, "prod")!!

    assertContains(result, "ifed task init", message = "Drift message must suggest running ifed task init")
  }

  // -------------------------------------------------------------------------
  // Unknown package (used by plan but absent from catalog)
  // -------------------------------------------------------------------------

  @Test
  fun `computeDriftMessage is not null when plan uses package not in catalog`() {
    val used = setOf(PlanDepsProbe.UsedPackage("pandas", "1.0.0"))
    val catalog = mapOf("torch" to "2.11.0")

    val result = computeDriftMessage(used, catalog, taskDir, "prod")

    assertNotNull(result, "Expected a drift message for unknown package")
  }

  @Test
  fun `computeDriftMessage reports not in catalog for unknown package`() {
    val used = setOf(PlanDepsProbe.UsedPackage("pandas", "1.0.0"))
    val catalog = mapOf("torch" to "2.11.0")

    val result = computeDriftMessage(used, catalog, taskDir, "prod")!!

    assertContains(result, "pandas", message = "Drift message must name the unknown package")
    assertContains(result, "not in", message = "Drift message must say 'not in catalog'")
  }

  @Test
  fun `computeDriftMessage includes the local version of unknown package`() {
    val used = setOf(PlanDepsProbe.UsedPackage("pandas", "2.2.0"))
    val catalog = emptyMap<String, String>()

    val result = computeDriftMessage(used, catalog, taskDir, "prod")!!

    assertContains(result, "2.2.0", message = "Drift message must include the local version of the unknown package")
  }

  // -------------------------------------------------------------------------
  // Combined: mismatches + unknowns in the same report
  // -------------------------------------------------------------------------

  @Test
  fun `computeDriftMessage reports both mismatches and unknowns when both are present`() {
    val used = setOf(
      PlanDepsProbe.UsedPackage("torch", "2.10.0"),   // mismatch: catalog has 2.11.0
      PlanDepsProbe.UsedPackage("pandas", "1.0.0"),   // unknown: not in catalog
    )
    val catalog = mapOf("torch" to "2.11.0")

    val result = computeDriftMessage(used, catalog, taskDir, "prod")!!

    assertContains(result, "torch", message = "Drift message must mention 'torch' (mismatch)")
    assertContains(result, "pandas", message = "Drift message must mention 'pandas' (unknown)")
    assertContains(result, "2.10.0", message = "Drift message must show torch local version")
    assertContains(result, "2.11.0", message = "Drift message must show torch catalog version")
    assertContains(result, "not in", message = "Drift message must say 'not in catalog' for pandas")
  }

  // -------------------------------------------------------------------------
  // Empty catalog
  // -------------------------------------------------------------------------

  @Test
  fun `computeDriftMessage reports all used packages as unknown when catalog is empty`() {
    val used = setOf(
      PlanDepsProbe.UsedPackage("torch", "2.11.0"),
      PlanDepsProbe.UsedPackage("safetensors", "0.7.0"),
    )

    val result = computeDriftMessage(used, emptyMap(), taskDir, "prod")!!

    assertContains(result, "torch", message = "Drift message must name torch as unknown")
    assertContains(result, "safetensors", message = "Drift message must name safetensors as unknown")
  }

  // -------------------------------------------------------------------------
  // Package present in catalog but NOT used by plan — must not cause drift
  // -------------------------------------------------------------------------

  @Test
  fun `computeDriftMessage does not flag packages that are in catalog but not used by plan`() {
    val used = setOf(PlanDepsProbe.UsedPackage("torch", "2.11.0"))
    val catalog = mapOf(
      "torch" to "2.11.0",
      "numpy" to "99.0.0",   // different version but plan does not use it
    )

    val result = computeDriftMessage(used, catalog, taskDir, "prod")

    assertNull(result, "Packages in catalog but not used by plan must not cause drift")
  }
}
