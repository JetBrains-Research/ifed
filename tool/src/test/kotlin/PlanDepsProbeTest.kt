package org.jetbrains.ifed.tool

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Unit tests for [PlanDepsProbe].
 *
 * Cases that need a working python3 on PATH are gated behind [assumeTrue] so
 * they are silently skipped in environments without Python.
 */
class PlanDepsProbeTest {

  @TempDir
  lateinit var planDir: Path

  // -------------------------------------------------------------------------
  // Environment helpers
  // -------------------------------------------------------------------------

  private fun isPython3Available(): Boolean = try {
    val p = ProcessBuilder("python3", "--version").redirectErrorStream(true).start()
    p.inputStream.bufferedReader().readText()
    p.waitFor() == 0
  } catch (_: Exception) {
    false
  }

  private fun python3Path(): Path = Path.of(
    ProcessBuilder("which", "python3")
      .redirectErrorStream(true)
      .start()
      .let {
        val out = it.inputStream.bufferedReader().readText().trim()
        it.waitFor()
        out
      }
  )

  // -------------------------------------------------------------------------
  // Happy path: empty plan
  // -------------------------------------------------------------------------

  @Test
  fun `probe on plan with only a comment returns empty or stdlib-only set`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    planDir.resolve("plan.py").writeText("# empty plan\n")

    val result = PlanDepsProbe.probe(python3Path(), planDir)

    // stdlib modules have no dist metadata → PackageNotFoundError is caught and
    // skipped, so the probe must return an empty set.
    assertTrue(result.isEmpty(), "Expected empty set for stdlib-only plan, got: $result")
  }

  // -------------------------------------------------------------------------
  // Happy path: stdlib imports only (no version → filtered out)
  // -------------------------------------------------------------------------

  @Test
  fun `probe on plan importing only stdlib modules returns empty set`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    planDir.resolve("plan.py").writeText(
      """
      import json
      import sys
      import os
      """.trimIndent()
    )

    val result = PlanDepsProbe.probe(python3Path(), planDir)

    // json / sys / os are stdlib; importlib.metadata.version raises
    // PackageNotFoundError for them → all filtered → empty set.
    assertTrue(result.isEmpty(), "Expected empty set for stdlib-only plan, got: $result")
  }

  // -------------------------------------------------------------------------
  // planDir is on PYTHONPATH — regression test for the sibling-module bug
  // -------------------------------------------------------------------------

  @Test
  fun `probe succeeds when plan imports a sibling module in the same directory`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    // helper.py lives alongside plan.py in planDir.
    // Before the PYTHONPATH fix the subprocess would fail with ModuleNotFoundError
    // because CPython sets sys.path[0] to the *script* dir (tmp), not the cwd.
    planDir.resolve("helper.py").writeText("HELPER_VAR = 1\n")
    planDir.resolve("plan.py").writeText(
      """
      from helper import HELPER_VAR
      assert HELPER_VAR == 1
      """.trimIndent()
    )

    // Must not throw — PYTHONPATH is set to planDir so the import resolves.
    val result = PlanDepsProbe.probe(python3Path(), planDir)

    // helper.py is not an installed distribution → no entries expected.
    assertTrue(result is Set, "probe must return a Set")
  }

  // -------------------------------------------------------------------------
  // Error: plan imports a nonexistent package
  // -------------------------------------------------------------------------

  @Test
  fun `probe throws when plan imports nonexistent package`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    planDir.resolve("plan.py").writeText("import nonexistent_package_xyz_abc\n")

    val ex = assertFailsWith<IllegalStateException>(
      "Expected probe to throw for a broken plan import"
    ) {
      PlanDepsProbe.probe(python3Path(), planDir)
    }

    val msg = ex.message ?: ""
    assertTrue(
      msg.contains("nonexistent_package_xyz_abc") || msg.contains("ModuleNotFoundError"),
      "Exception message should reference the missing package or error type, got: $msg",
    )
  }

  // -------------------------------------------------------------------------
  // Error: plan has a syntax error
  // -------------------------------------------------------------------------

  @Test
  fun `probe throws when plan has a syntax error`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    planDir.resolve("plan.py").writeText("def broken(:\n")

    val ex = assertFailsWith<IllegalStateException>(
      "Expected probe to throw for a plan with a syntax error"
    ) {
      PlanDepsProbe.probe(python3Path(), planDir)
    }

    val msg = ex.message ?: ""
    assertTrue(
      msg.contains("SyntaxError") || msg.contains("exit 1") || msg.contains("exit 2") || msg.contains("failed"),
      "Exception message should indicate the subprocess failed, got: $msg",
    )
  }

  // -------------------------------------------------------------------------
  // Error: venvPython points to a nonexistent binary
  // -------------------------------------------------------------------------

  @Test
  fun `probe throws when venvPython does not exist`() {
    planDir.resolve("plan.py").writeText("# empty\n")
    val fakePython = planDir.resolve("no-such-python")

    assertFailsWith<Exception>(
      "Expected probe to throw when the python binary does not exist"
    ) {
      PlanDepsProbe.probe(fakePython, planDir)
    }
  }

  // -------------------------------------------------------------------------
  // Error: planDir does not contain plan.py  (probe fails with import error)
  // -------------------------------------------------------------------------

  @Test
  fun `probe throws when plan py is missing from planDir`() {
    assumeTrue(isPython3Available(), "Skipping: python3 not available")
    // planDir is empty — no plan.py.

    val ex = assertFailsWith<IllegalStateException>(
      "Expected probe to throw when plan.py is missing"
    ) {
      PlanDepsProbe.probe(python3Path(), planDir)
    }

    val msg = ex.message ?: ""
    assertTrue(
      msg.contains("ModuleNotFoundError") || msg.contains("plan") || msg.contains("failed"),
      "Exception message should mention 'plan' or ModuleNotFoundError, got: $msg",
    )
  }

  // -------------------------------------------------------------------------
  // Timeout (CI-only): plan that sleeps longer than the probe timeout
  // -------------------------------------------------------------------------

  @Test
  fun `probe throws when plan subprocess does not finish within timeout`() {
    // This test actually waits 30 seconds if the timeout is not configurable.
    // Gate on CI to avoid slowing local development runs.
    assumeTrue(
      System.getenv("CI") != null,
      "Skipping timeout test outside of CI (would wait 30s)"
    )
    assumeTrue(isPython3Available(), "Skipping: python3 not available")

    planDir.resolve("plan.py").writeText(
      """
      import time
      time.sleep(120)
      """.trimIndent()
    )

    val ex = assertFailsWith<IllegalStateException>(
      "Expected probe to throw on timeout"
    ) {
      PlanDepsProbe.probe(python3Path(), planDir)
    }

    val msg = ex.message ?: ""
    assertTrue(
      msg.contains("timed out") || msg.contains("30"),
      "Exception message should mention timeout, got: $msg",
    )
  }
}
