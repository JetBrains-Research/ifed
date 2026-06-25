package org.jetbrains.ifed.engine.pytorch.common

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("unit")
class PyprojectWorkspaceTest {

  private val memberToml = """
    [project]
    name = "trigger-train"
    dependencies = ["trigger-data", "ifed-pytorch-player == 2.0.3", "torch==2.4.0"]

    [tool.uv.sources]
    trigger-data = { workspace = true }

    [[tool.uv.index]]
    name = "jetbrains_fed"
    url = "https://packages.jetbrains.team/pypi/p/fed/python/simple/"
  """.trimIndent()

  @Test
  fun `local workspace source is excluded from extras`() {
    val deps = Pyproject.parse(memberToml, catalog = mapOf("torch" to "2.4.0"))
    assertEquals(mapOf("torch" to "==2.4.0"), deps.catalogPins)
    // trigger-data ships as source; only the real index extra remains
    assertEquals(listOf("ifed_pytorch_player"), deps.extras.map { it.name })
  }

  @Test
  fun `local source names are normalized`() {
    assertEquals(setOf("trigger_data"), Pyproject.localSourceNames(memberToml))
  }

  @Test
  fun `parses declared indexes`() {
    val indexes = Pyproject.parseIndexes(memberToml)
    assertEquals(1, indexes.size)
    assertEquals("jetbrains_fed", indexes[0].name)
    assertEquals("https://packages.jetbrains.team/pypi/p/fed/python/simple/", indexes[0].url)
  }

  @Test
  fun `allowed index resolves`() {
    val resolved = Pyproject.resolveAllowedIndexes(
      Pyproject.parseIndexes(memberToml),
      allowList = listOf("https://packages.jetbrains.team/pypi/p/fed/python/simple"),
    )
    assertEquals(listOf("https://packages.jetbrains.team/pypi/p/fed/python/simple/"), resolved)
  }

  @Test
  fun `disallowed index fails fast`() {
    val ex = assertFailsWith<IllegalArgumentException> {
      Pyproject.resolveAllowedIndexes(Pyproject.parseIndexes(memberToml), allowList = listOf(Pyproject.PYPI_INDEX))
    }
    assertTrue(ex.message!!.contains("jetbrains_fed"))
  }

  @Test
  fun `no declared index uses pypi when allowed, else the allow-list`() {
    assertEquals(
      listOf(Pyproject.PYPI_INDEX),
      Pyproject.resolveAllowedIndexes(emptyList(), allowList = listOf(Pyproject.PYPI_INDEX)),
    )
    // No declared index, PyPI not allowed: fall back to the operator's allowed index.
    assertEquals(
      listOf("https://example.com/simple/"),
      Pyproject.resolveAllowedIndexes(emptyList(), allowList = listOf("https://example.com/simple/")),
    )
  }

  @Test
  fun `pypi stays the base index so public deps resolve alongside a declared private index`() {
    // The pytorch-iris-classification regression: tabulate (PyPI) + a jetbrains_fed declaration.
    val resolved = Pyproject.resolveAllowedIndexes(
      Pyproject.parseIndexes(memberToml),
      allowList = listOf(Pyproject.PYPI_INDEX, "https://packages.jetbrains.team/pypi/p/fed/python/simple/"),
    )
    assertEquals(
      listOf(Pyproject.PYPI_INDEX, "https://packages.jetbrains.team/pypi/p/fed/python/simple/"),
      resolved,
    )
  }

  @Test
  fun `detects workspace table`() {
    assertTrue(Pyproject.hasWorkspaceTable("[tool.uv.workspace]\nmembers = [\"a\"]\n"))
    assertFalse(Pyproject.hasWorkspaceTable(memberToml))
  }
}
