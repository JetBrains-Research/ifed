package buildsrc.convention

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

class PytorchDependenciesTest {
  @TempDir
  lateinit var root: File

  private val abi = "engine/pytorch/python/abi/agent/pyproject.toml"
  private val sdk = "engine/pytorch/python/sdk/pyproject.toml"
  private val executor = "engine/pytorch/server/src/main/resources/pyproject.toml"

  private fun write(path: String, dependencies: String = "\"torch==2.15.1\""): File = root.resolve(path).apply {
    parentFile.mkdirs()
    writeText("""
      [tool.example]
      version = "9.9.9"
      dependencies = ["torch==0.0.1"]
      [project]
      dependencies = [$dependencies]
    """.trimIndent())
  }

  private fun matchingProjects() = listOf(abi, sdk, executor).forEach { write(it) }

  @Test
  fun `reads the exact project dependency and ignores other tables and package names`() {
    val file = write(abi, "\"torchvision==0.1.0\", \" Torch == 2.15.1 \"")
    assertEquals("2.15.1", PytorchDependencies.readVersion(file))
  }

  @Test
  fun `matching projects return the authoritative version`() {
    matchingProjects()
    assertEquals("2.15.1", PytorchDependencies.version(root))
  }

  @ParameterizedTest
  @ValueSource(strings = ["engine/pytorch/python/sdk/pyproject.toml", "engine/pytorch/server/src/main/resources/pyproject.toml"])
  fun `mismatch identifies the consumer and both versions`(consumer: String) {
    matchingProjects()
    write(consumer, "\"torch==2.14.0\"")
    val error = assertThrows(IllegalArgumentException::class.java) { PytorchDependencies.version(root) }
    assertTrue(error.message!!.contains(consumer))
    assertTrue(error.message!!.contains("expected torch==2.15.1"))
    assertTrue(error.message!!.contains("found torch==2.14.0"))
  }

  @ParameterizedTest
  @ValueSource(strings = ["", "\"torchvision==1.0.0\"", "\"torch\"", "\"torch>=2.14.0\"",
    "\"torch==2.14.*\"", "\"torch==2.14.0; sys_platform == 'linux'\"",
    "\"torch==2.14.0\", \"torch==2.15.0\""])
  fun `rejects missing ambiguous and non-exact dependencies`(dependencies: String) {
    val file = write(abi, dependencies)
    val error = assertThrows(RuntimeException::class.java) { PytorchDependencies.readVersion(file) }
    assertTrue(error.message!!.contains(file.path))
  }

  @Test
  fun `rejects invalid TOML`() {
    val file = write(abi).apply { writeText("[project\n") }
    val error = assertThrows(IllegalArgumentException::class.java) { PytorchDependencies.readVersion(file) }
    assertTrue(error.message!!.contains("invalid TOML"))
  }

  @Test
  fun `ABI version comes from project version regardless of earlier tables`() {
    val file = root.resolve("pyproject.toml").apply {
      writeText("[tool.example]\nversion = \"9.9.9\"\n[project]\nversion = \"3.0.2\"\n")
    }
    assertEquals("3.0.2", PytorchDependencies.readProjectVersion(file))
  }

  @Test
  fun `another table version cannot replace a missing project version`() {
    val file = root.resolve("pyproject.toml").apply { writeText("[tool.example]\nversion = \"9.9.9\"\n") }
    val error = assertThrows(IllegalStateException::class.java) { PytorchDependencies.readProjectVersion(file) }
    assertTrue(error.message!!.contains("missing project.version"))
  }
}
