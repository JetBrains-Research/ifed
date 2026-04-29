package org.jetbrains.ifed.tool

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PytorchVenvDiscoveryTest {

  @TempDir
  lateinit var tmpDir: Path

  private fun makeFakeVenv(at: Path): Path {
    val venv = at.resolve(".venv")
    val bin = venv.resolve("bin")
    bin.createDirectories()
    Files.createFile(bin.resolve("python"))
    return venv
  }

  private fun makePyproject(at: Path) {
    Files.writeString(at.resolve("pyproject.toml"), "[project]\nname = \"x\"\n")
  }

  @Test
  fun `find returns venv in task dir when present`() {
    val task = tmpDir.resolve("task").also { it.createDirectories() }
    val venv = makeFakeVenv(task)
    makePyproject(task)
    assertEquals(venv.toAbsolutePath().normalize(), findPytorchVenv(task))
  }

  @Test
  fun `find walks up to parent dir for venv`() {
    val parent = tmpDir.resolve("project").also { it.createDirectories() }
    val task = parent.resolve("nested").also { it.createDirectories() }
    val venv = makeFakeVenv(parent)
    makePyproject(parent)
    assertEquals(venv.toAbsolutePath().normalize(), findPytorchVenv(task))
  }

  @Test
  fun `find stops at pyproject toml boundary so it does not escape project root`() {
    // outer/.venv exists but outer/inner/pyproject.toml is the project root
    val outer = tmpDir.resolve("outer").also { it.createDirectories() }
    makeFakeVenv(outer)
    val inner = outer.resolve("inner").also { it.createDirectories() }
    makePyproject(inner)
    val task = inner.resolve("subdir").also { it.createDirectories() }
    // task → walk up → inner has pyproject.toml but no .venv → stop. Outer is unreachable.
    assertNull(findPytorchVenv(task))
  }

  @Test
  fun `find prefers nearer venv when both task dir and ancestor have venv`() {
    val parent = tmpDir.resolve("project").also { it.createDirectories() }
    makeFakeVenv(parent)
    val task = parent.resolve("nested").also { it.createDirectories() }
    val nearer = makeFakeVenv(task)
    makePyproject(parent)
    assertEquals(nearer.toAbsolutePath().normalize(), findPytorchVenv(task))
  }

  @Test
  fun `find returns null when no venv exists anywhere`() {
    val task = tmpDir.resolve("orphan").also { it.createDirectories() }
    makePyproject(task)
    assertNull(findPytorchVenv(task))
  }

  @Test
  fun `find ignores venv directory without bin python`() {
    val task = tmpDir.resolve("task").also { it.createDirectories() }
    // .venv exists but is empty — should not be treated as a venv
    task.resolve(".venv").createDirectories()
    makePyproject(task)
    assertNull(findPytorchVenv(task))
  }

  @Test
  fun `find returns venv in same dir as pyproject toml`() {
    val task = tmpDir.resolve("task").also { it.createDirectories() }
    val venv = makeFakeVenv(task)
    makePyproject(task)
    // Both .venv and pyproject.toml at the same level — venv must be returned
    assertEquals(venv.toAbsolutePath().normalize(), findPytorchVenv(task))
  }
}
