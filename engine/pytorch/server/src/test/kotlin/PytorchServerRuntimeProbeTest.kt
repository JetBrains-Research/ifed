package org.jetbrains.ifed.engine.pytorch.server

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Unit tests for [PytorchServerRuntimeProbe].
 *
 * Happy-path tests rely on the shared PyTorch test venv set up by the `setupPytorchVenv`
 * Gradle task; the path is injected via the `pytorch.test.venv` system property.
 * Tests that require the venv use [assumeTrue] to skip gracefully when the property
 * is absent (e.g. builds without PyTorch).
 */
class PytorchServerRuntimeProbeTest {

  companion object {
    /** Returns the venv path when the system property is set, null otherwise. */
    private fun venvDirOrNull(): Path? =
      System.getProperty("pytorch.test.venv")?.let { Path.of(it) }
  }

  // -------------------------------------------------------------------
  // Happy path
  // -------------------------------------------------------------------

  @Test
  @Tag("pytorch")
  fun `probe returns non-null basePrefix that is an existing directory`() {
    val venvDir = venvDirOrNull()
    assumeTrue(venvDir != null, "pytorch.test.venv system property not set — skipping")
    requireNotNull(venvDir)

    val runtime = PytorchServerRuntimeProbe.probe(venvDir)

    assertTrue(
      Files.isDirectory(runtime.basePrefix),
      "basePrefix should be an existing directory, got: ${runtime.basePrefix}"
    )
  }

  @Test
  @Tag("pytorch")
  fun `probe returns libpython that is an existing file`() {
    val venvDir = venvDirOrNull()
    assumeTrue(venvDir != null, "pytorch.test.venv system property not set — skipping")
    requireNotNull(venvDir)

    val runtime = PytorchServerRuntimeProbe.probe(venvDir)

    assertTrue(
      Files.exists(runtime.libpython),
      "libpython should be an existing file, got: ${runtime.libpython}"
    )
    assertFalse(
      Files.isDirectory(runtime.libpython),
      "libpython should be a file, not a directory: ${runtime.libpython}"
    )
  }

  @Test
  @Tag("pytorch")
  fun `probe returns non-empty extraReadablePaths`() {
    val venvDir = venvDirOrNull()
    assumeTrue(venvDir != null, "pytorch.test.venv system property not set — skipping")
    requireNotNull(venvDir)

    val runtime = PytorchServerRuntimeProbe.probe(venvDir)

    assertTrue(
      runtime.extraReadablePaths.isNotEmpty(),
      "extraReadablePaths must not be empty"
    )
  }

  @Test
  @Tag("pytorch")
  fun `probe extraReadablePaths contains the libpython parent directory`() {
    val venvDir = venvDirOrNull()
    assumeTrue(venvDir != null, "pytorch.test.venv system property not set — skipping")
    requireNotNull(venvDir)

    val runtime = PytorchServerRuntimeProbe.probe(venvDir)

    val libpythonParent = runtime.libpython.parent
    assertNotNull(libpythonParent, "libpython must have a parent directory")
    assertTrue(
      runtime.extraReadablePaths.contains(libpythonParent),
      "extraReadablePaths should contain libpython's parent directory ($libpythonParent), " +
        "got: ${runtime.extraReadablePaths}"
    )
  }

  @Test
  @Tag("pytorch")
  fun `probe result is consistent across two calls to the same venv`() {
    val venvDir = venvDirOrNull()
    assumeTrue(venvDir != null, "pytorch.test.venv system property not set — skipping")
    requireNotNull(venvDir)

    val first = PytorchServerRuntimeProbe.probe(venvDir)
    val second = PytorchServerRuntimeProbe.probe(venvDir)

    assertTrue(
      first.basePrefix == second.basePrefix && first.libpython == second.libpython,
      "probe() should return the same paths on repeated calls for the same venv"
    )
  }

  // -------------------------------------------------------------------
  // Error path: nonexistent venv
  // -------------------------------------------------------------------

  @Test
  fun `probe with nonexistent venv path throws an exception`(@TempDir tempDir: Path) {
    val nonexistentVenv = tempDir.resolve("does_not_exist")

    assertFailsWith<IllegalArgumentException> {
      PytorchServerRuntimeProbe.probe(nonexistentVenv)
    }
  }

  // -------------------------------------------------------------------
  // Error path: directory exists but has no bin/python3
  // -------------------------------------------------------------------

  @Test
  fun `probe with directory lacking bin python3 throws an exception`(@TempDir tempDir: Path) {
    // The directory exists but is empty — no bin/python3 inside.
    assertFailsWith<IllegalArgumentException> {
      PytorchServerRuntimeProbe.probe(tempDir)
    }
  }

  @Test
  fun `probe with directory that has bin subdirectory but no python3 throws an exception`(@TempDir tempDir: Path) {
    // Create a "bin/" directory with an unrelated file — still no python3 executable.
    val binDir = tempDir.resolve("bin")
    Files.createDirectories(binDir)
    Files.writeString(binDir.resolve("pip"), "#!/bin/sh\necho pip\n")

    assertFailsWith<IllegalArgumentException> {
      PytorchServerRuntimeProbe.probe(tempDir)
    }
  }

  // -------------------------------------------------------------------
  // Error path: venvDir is a file, not a directory
  // -------------------------------------------------------------------

  @Test
  fun `probe with a file path instead of directory throws IllegalArgumentException`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("not-a-dir.txt")
    Files.writeString(file, "content")

    assertFailsWith<IllegalArgumentException> {
      PytorchServerRuntimeProbe.probe(file)
    }
  }
}
