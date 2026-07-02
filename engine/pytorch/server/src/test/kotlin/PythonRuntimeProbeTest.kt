package org.jetbrains.ifed.engine.pytorch.server

import org.jetbrains.ifed.common.pyruntime.PythonRuntimeProbe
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

class PythonRuntimeProbeTest {

  companion object {
    /** Returns the venv path when the system property is set, null otherwise. */
    private fun venvDirOrNull(): Path? =
      System.getProperty("pytorch.test.venv")?.let { Path.of(it) }
  }

  @Test
  @Tag("pytorch")
  fun `probe returns non-null basePrefix that is an existing directory`() {
    val venvDir = venvDirOrNull()
    assumeTrue(venvDir != null, "pytorch.test.venv system property not set — skipping")
    requireNotNull(venvDir)

    val runtime = PythonRuntimeProbe.probe(venvDir)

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

    val runtime = PythonRuntimeProbe.probe(venvDir)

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

    val runtime = PythonRuntimeProbe.probe(venvDir)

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

    val runtime = PythonRuntimeProbe.probe(venvDir)

    val libpythonParent = runtime.libpython.parent
    assertNotNull(libpythonParent, "libpython must have a parent directory")
    assertTrue(
      runtime.extraReadablePaths.contains(libpythonParent),
      "extraReadablePaths should contain libpython's parent directory ($libpythonParent), " +
        "got: ${runtime.extraReadablePaths}"
    )
  }

  @Test
  fun `probe with nonexistent venv path throws an exception`(@TempDir tempDir: Path) {
    val nonexistentVenv = tempDir.resolve("does_not_exist")

    assertFailsWith<IllegalArgumentException> {
      PythonRuntimeProbe.probe(nonexistentVenv)
    }
  }

  @Test
  fun `probe with directory lacking bin python3 throws an exception`(@TempDir tempDir: Path) {
    // The directory exists but is empty — no bin/python3 inside.
    assertFailsWith<IllegalArgumentException> {
      PythonRuntimeProbe.probe(tempDir)
    }
  }

  @Test
  fun `probe with a file path instead of directory throws IllegalArgumentException`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("not-a-dir.txt")
    Files.writeString(file, "content")

    assertFailsWith<IllegalArgumentException> {
      PythonRuntimeProbe.probe(file)
    }
  }
}
