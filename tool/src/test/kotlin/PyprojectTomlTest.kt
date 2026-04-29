package org.jetbrains.ifed.tool

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PyprojectTomlTest {

  @TempDir
  lateinit var tmpDir: Path

  private fun write(content: String): Path {
    val file = tmpDir.resolve("pyproject.toml")
    Files.writeString(file, content)
    return file
  }

  @Test
  fun `extracts simple dependencies array`() {
    val toml = write("""
      [project]
      name = "demo"
      version = "0.1.0"
      dependencies = [
          "torch>=2.0",
          "safetensors>=0.4",
          "pyyaml>=6.0",
      ]
    """.trimIndent())
    val deps = readPyprojectDependencies(toml)
    assertEquals(listOf("torch>=2.0", "safetensors>=0.4", "pyyaml>=6.0"), deps)
  }

  @Test
  fun `returns empty list when no dependencies key`() {
    val toml = write("""
      [project]
      name = "demo"
      version = "0.1.0"
    """.trimIndent())
    assertTrue(readPyprojectDependencies(toml).isEmpty())
  }

  @Test
  fun `returns empty list when dependencies array is empty`() {
    val toml = write("""
      [project]
      name = "demo"
      version = "0.1.0"
      dependencies = []
    """.trimIndent())
    assertTrue(readPyprojectDependencies(toml).isEmpty())
  }

  @Test
  fun `fails when file does not exist`() {
    val missing = tmpDir.resolve("nope.toml")
    assertFailsWith<IllegalArgumentException> { readPyprojectDependencies(missing) }
  }

  @Test
  fun `fails on syntactically invalid toml`() {
    val toml = write("[project\nname = nope")
    assertFailsWith<IllegalStateException> { readPyprojectDependencies(toml) }
  }

  @Test
  fun `fails when dependency entry is not a string`() {
    val toml = write("""
      [project]
      dependencies = [123]
    """.trimIndent())
    assertFailsWith<IllegalArgumentException> { readPyprojectDependencies(toml) }
  }
}
