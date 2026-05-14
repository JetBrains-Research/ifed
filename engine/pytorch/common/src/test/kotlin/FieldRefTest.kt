package org.jetbrains.ifed.engine.pytorch.common

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FieldRefTest {

  companion object {
    val venvDir: Path = Path.of(
      System.getProperty("pytorch.test.venv")
        ?: error("pytorch.test.venv system property not set — run tests via ./gradlew :engine:pytorch:common:test")
    )

    val python: String get() = venvDir.resolve("bin/python").toString()

    private val SCRIPT_FIELDS_DECLARED = """
import sys
import torch
from ifed import Dataset, Float, Int

class Sample(Dataset):
    x = Float
    y = Int

inst = Sample()
inst.x = torch.tensor([1.0, 2.0])
inst.y = torch.tensor([3, 4])

refs = inst.fields()
names = [r.name for r in refs]
dtypes = [r.dtype.__name__ for r in refs]
shapes = [list(r.value.shape) for r in refs]

print("count:", len(refs))
for r in refs:
    print(f"name={r.name} dtype={r.dtype.__name__} shape={list(r.value.shape)}")
""".trimIndent()

    private val SCRIPT_FIELDS_DYNAMIC = """
import sys
import torch
from ifed import Dataset, Float, Int

class Sample(Dataset):
    x = Float

inst = Sample()
inst.x = torch.tensor([1.0])
inst.extra = torch.tensor([9.0, 8.0])

refs = inst.fields()
print("count:", len(refs))
for r in refs:
    print(f"name={r.name} dtype={r.dtype.__name__} shape={list(r.value.shape)}")
""".trimIndent()

    private val SCRIPT_FIELDS_EMPTY_DATASET = """
import sys
import torch
from ifed import Dataset, Float, Int

class Empty(Dataset):
    pass

inst = Empty()
refs = inst.fields()
print("count:", len(refs))
""".trimIndent()

    private val SCRIPT_FIELDREF_REPR = """
import sys
import torch
from ifed import Dataset, Float, Int, FieldRef

class Sample(Dataset):
    x = Float

inst = Sample()
inst.x = torch.tensor([1.0, 2.0, 3.0])
refs = inst.fields()
r = refs[0]
print("repr:", repr(r))
""".trimIndent()
  }

  private fun ensureIfed(workDir: Path) {
    val ifedPy = workDir.resolve("ifed.py")
    if (!ifedPy.toFile().exists()) {
      val src = FieldRefTest::class.java.classLoader.getResource("ifed.py")!!.readText()
      ifedPy.toFile().writeText(src)
    }
  }

  private fun runPython(workDir: Path, vararg args: String): Pair<String, Int> {
    val cmd = listOf(python) + args.toList()
    val proc = ProcessBuilder(cmd)
      .directory(workDir.toFile())
      .redirectErrorStream(true)
      .start()
    val out = proc.inputStream.bufferedReader().readText()
    return out to proc.waitFor()
  }

  private fun runScript(workDir: Path, script: String): Pair<String, Int> {
    ensureIfed(workDir)
    val file = workDir.resolve("_test_script.py")
    file.writeText(script)
    return runPython(workDir, file.toString())
  }

  @Test
  fun `fields() returns FieldRef entries for all declared fields with correct name dtype and shape`(
    @TempDir workDir: Path,
  ) {
    val (out, exit) = runScript(workDir, SCRIPT_FIELDS_DECLARED)
    assertEquals(0, exit, "script must exit 0:\n$out")

    val lines = out.lines().filter { it.isNotBlank() }
    val countLine = lines.first { it.startsWith("count:") }
    assertEquals("count: 2", countLine.trim(), "must have 2 declared fields")

    val xLine = lines.first { it.contains("name=x") }
    assertTrue(xLine.contains("dtype=float"), "x dtype must be float")
    assertTrue(xLine.contains("shape=[2]"), "x shape must be [2]")

    val yLine = lines.first { it.contains("name=y") }
    assertTrue(yLine.contains("dtype=int"), "y dtype must be int")
    assertTrue(yLine.contains("shape=[2]"), "y shape must be [2]")
  }

  @Test
  fun `fields() includes dynamically set tensor columns not declared in the class`(
    @TempDir workDir: Path,
  ) {
    val (out, exit) = runScript(workDir, SCRIPT_FIELDS_DYNAMIC)
    assertEquals(0, exit, "script must exit 0:\n$out")

    val lines = out.lines().filter { it.isNotBlank() }
    val countLine = lines.first { it.startsWith("count:") }
    assertEquals("count: 2", countLine.trim(), "must have declared field plus dynamic column")

    assertTrue(lines.any { it.contains("name=x") }, "declared field x must appear")
    assertTrue(lines.any { it.contains("name=extra") }, "dynamic column extra must appear")
  }

  @Test
  fun `fields() returns empty list for Dataset instance with no fields set`(
    @TempDir workDir: Path,
  ) {
    val (out, exit) = runScript(workDir, SCRIPT_FIELDS_EMPTY_DATASET)
    assertEquals(0, exit, "script must exit 0:\n$out")
    assertTrue(out.contains("count: 0"), "empty dataset must produce count: 0;\ngot:\n$out")
  }

  @Test
  fun `FieldRef repr contains name dtype and shape`(
    @TempDir workDir: Path,
  ) {
    val (out, exit) = runScript(workDir, SCRIPT_FIELDREF_REPR)
    assertEquals(0, exit, "script must exit 0:\n$out")
    val reprLine = out.lines().first { it.startsWith("repr:") }
    assertTrue(reprLine.contains("'x'") || reprLine.contains("\"x\""), "repr must include field name")
    assertTrue(reprLine.contains("float"), "repr must include dtype")
    assertTrue(reprLine.contains("shape="), "repr must include shape")
  }
}
