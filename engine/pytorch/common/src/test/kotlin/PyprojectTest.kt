package org.jetbrains.ifed.engine.pytorch.common

import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PyprojectTest {

  // ---------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------

  private fun pyproject(vararg deps: String): String {
    val depsBlock = deps.joinToString("\n") { "    \"$it\"," }
    return """
      [project]
      name = "test-task"
      requires-python = ">=3.10"
      dependencies = [
      $depsBlock
      ]
    """.trimIndent()
  }

  private fun pyprojectWithMarkers(catalogDeps: List<String>, extraDeps: List<String>): String {
    val catalogBlock = catalogDeps.joinToString("\n") { "    \"$it\"," }
    val extraBlock = extraDeps.joinToString("\n") { "    \"$it\"," }
    return """
      [project]
      name = "test-task"
      requires-python = ">=3.10"
      dependencies = [
      # IFED:CATALOG-START
      $catalogBlock
      # IFED:CATALOG-END
      $extraBlock
      ]
    """.trimIndent()
  }

  private val baseCatalog = mapOf("torch" to "2.11.0", "numpy" to "2.4.4")

  // ---------------------------------------------------------------------------
  // parse()
  // ---------------------------------------------------------------------------

  @Test
  fun `parse splits catalog pins and extras correctly`() {
    val content = pyproject("torch==2.11.0", "numpy==2.4.4", "requests>=2.32")

    val result = Pyproject.parse(content, baseCatalog)

    assertEquals(mapOf("torch" to "==2.11.0", "numpy" to "==2.4.4"), result.catalogPins)
    assertEquals(1, result.extras.size)
    assertEquals("requests", result.extras[0].name)
    assertEquals(">=2.32", result.extras[0].constraint)
  }

  @Test
  fun `parse returns empty TaskDependencies when no dependencies section present`() {
    val content = """
      [project]
      name = "empty-task"
      requires-python = ">=3.10"
    """.trimIndent()

    val result = Pyproject.parse(content, baseCatalog)

    assertTrue(result.catalogPins.isEmpty())
    assertTrue(result.extras.isEmpty())
  }

  @Test
  fun `parse normalizes dependency name to lowercase`() {
    val content = pyproject("Requests>=2.0")

    val result = Pyproject.parse(content, emptyMap())

    assertEquals("requests", result.extras[0].name)
  }

  @Test
  fun `parse recognises catalog pin regardless of casing in pyproject`() {
    // "Torch" in file should match "torch" catalog key
    val content = pyproject("Torch==2.11.0", "requests>=2.32")

    val result = Pyproject.parse(content, baseCatalog)

    assertTrue(result.catalogPins.containsKey("torch"))
    assertEquals(1, result.extras.size)
  }

  @Test
  fun `parse returns empty extras when all deps are catalog entries`() {
    val content = pyproject("torch==2.11.0", "numpy==2.4.4")

    val result = Pyproject.parse(content, baseCatalog)

    assertTrue(result.extras.isEmpty())
    assertEquals(2, result.catalogPins.size)
  }

  @Test
  fun `parse returns empty catalogPins when no deps match catalog`() {
    val content = pyproject("requests>=2.32", "pillow>=10.0")

    val result = Pyproject.parse(content, baseCatalog)

    assertTrue(result.catalogPins.isEmpty())
    assertEquals(2, result.extras.size)
  }

  // ---------------------------------------------------------------------------
  // reconcile()
  // ---------------------------------------------------------------------------

  @Test
  fun `reconcile updates catalog dep versions and preserves extras`() {
    val content = pyproject("torch==2.10.0", "requests>=2.32")
    val result = Pyproject.reconcile(content, baseCatalog)
    assertTrue(result.contains("torch==2.11.0"))
    assertFalse(result.contains("torch==2.10.0"))
    assertTrue(result.contains("requests>=2.32"))
  }

  @Test
  fun `reconcile does not inject catalog entries not in pyproject`() {
    val content = pyproject("torch==2.10.0")
    val result = Pyproject.reconcile(content, baseCatalog)
    assertTrue(result.contains("torch==2.11.0"))
    assertFalse(result.contains("numpy"))
  }

  @Test
  fun `reconcile preserves non-catalog deps unchanged`() {
    val content = pyproject("requests>=2.32", "tabulate>=0.9")
    val result = Pyproject.reconcile(content, baseCatalog)
    assertTrue(result.contains("requests>=2.32"))
    assertTrue(result.contains("tabulate>=0.9"))
  }

  @Test
  fun `reconcile with no deps is no-op`() {
    val content = pyproject()
    val result = Pyproject.reconcile(content, baseCatalog)
    assertFalse(result.contains("torch"))
    assertFalse(result.contains("numpy"))
  }

  // ---------------------------------------------------------------------------
  // validateAgainstCatalog()
  // ---------------------------------------------------------------------------

  @Test
  fun `validateAgainstCatalog passes when all catalog entries match exactly`() {
    val deps = TaskDependencies(
      catalogPins = mapOf("torch" to "==2.11.0", "numpy" to "==2.4.4"),
      extras = emptyList(),
    )
    // No exception expected
    Pyproject.validateAgainstCatalog(deps, baseCatalog, "prod")
  }

  @Test
  fun `validateAgainstCatalog passes when catalog entry is absent from pyproject`() {
    val deps = TaskDependencies(
      catalogPins = mapOf("torch" to "==2.11.0"),
      extras = emptyList(),
    )
    Pyproject.validateAgainstCatalog(deps, baseCatalog, "prod")
  }

  @Test
  fun `validateAgainstCatalog throws with server alias when version mismatches`() {
    val deps = TaskDependencies(
      catalogPins = mapOf("torch" to "==2.10.0", "numpy" to "==2.4.4"),
      extras = emptyList(),
    )

    val ex = assertFailsWith<IllegalStateException> {
      Pyproject.validateAgainstCatalog(deps, baseCatalog, "staging")
    }
    assertContains(ex.message!!, "torch")
    assertContains(ex.message!!, "staging")
  }

  @Test
  fun `validateAgainstCatalog throws when extra shadows catalog name`() {
    val torchSpec = DependencySpec("torch", "==2.11.0", "torch==2.11.0")
    val deps = TaskDependencies(
      catalogPins = mapOf("numpy" to "==2.4.4"),
      extras = listOf(torchSpec),
    )

    val ex = assertFailsWith<IllegalStateException> {
      Pyproject.validateAgainstCatalog(deps, baseCatalog, "prod")
    }
    assertContains(ex.message!!, "torch")
  }

  @Test
  fun `validateAgainstCatalog throws when constraint is loose instead of pinned`() {
    // ">=2.11.0" is not the same as exact "2.11.0" — must fail
    val deps = TaskDependencies(
      catalogPins = mapOf("torch" to ">=2.11.0", "numpy" to "==2.4.4"),
      extras = emptyList(),
    )

    val ex = assertFailsWith<IllegalStateException> {
      Pyproject.validateAgainstCatalog(deps, baseCatalog, "prod")
    }
    assertContains(ex.message!!, "torch")
  }

  @Test
  fun `validateAgainstCatalog passes with no catalog entries and no pins`() {
    val deps = TaskDependencies(catalogPins = emptyMap(), extras = emptyList())

    // No exception expected
    Pyproject.validateAgainstCatalog(deps, emptyMap(), "prod")
  }

  // ---------------------------------------------------------------------------
  // normalize()
  // ---------------------------------------------------------------------------

  @Test
  fun `normalize is whitespace-insensitive`() {
    val a = pyproject("  Torch == 2.11.0  ")
    val b = pyproject("torch==2.11.0")

    assertEquals(Pyproject.normalize(b), Pyproject.normalize(a))
  }

  @Test
  fun `normalize is order-insensitive`() {
    val a = pyproject("torch==2.11.0", "numpy==2.4.4", "requests>=2.32")
    val b = pyproject("requests>=2.32", "numpy==2.4.4", "torch==2.11.0")

    assertEquals(Pyproject.normalize(a), Pyproject.normalize(b))
  }

  @Test
  fun `normalize lowercases package names`() {
    val mixed = pyproject("Numpy==2.4.4")
    val lower = pyproject("numpy==2.4.4")

    assertEquals(Pyproject.normalize(lower), Pyproject.normalize(mixed))
  }

  @Test
  fun `normalize returns empty string for pyproject with no dependencies`() {
    val content = """
      [project]
      name = "empty"
    """.trimIndent()

    assertEquals("", Pyproject.normalize(content))
  }

  // ---------------------------------------------------------------------------
  // taskEnvironmentKey()
  // ---------------------------------------------------------------------------

  @Test
  fun `taskEnvironmentKey returns 64-character hex string`() {
    val content = pyproject("torch==2.11.0", "numpy==2.4.4")

    val key = Pyproject.taskEnvironmentKey(content)

    assertEquals(64, key.length)
    assertTrue(key.all { it in '0'..'9' || it in 'a'..'f' })
  }

  @Test
  fun `taskEnvironmentKey is stable across project name changes`() {
    val a = pyproject("torch==2.11.0").replace("test-task", "task-a")
    val b = pyproject("torch==2.11.0").replace("test-task", "task-b")

    assertEquals(Pyproject.taskEnvironmentKey(a), Pyproject.taskEnvironmentKey(b))
  }

  @Test
  fun `taskEnvironmentKey is stable across dep ordering differences`() {
    val a = pyproject("torch==2.11.0", "numpy==2.4.4")
    val b = pyproject("numpy==2.4.4", "torch==2.11.0")

    assertEquals(Pyproject.taskEnvironmentKey(a), Pyproject.taskEnvironmentKey(b))
  }

  @Test
  fun `taskEnvironmentKey differs when extras change`() {
    val withRequests = pyproject("torch==2.11.0", "requests>=2.32")
    val withPillow = pyproject("torch==2.11.0", "pillow>=10.0")

    assertNotEquals(Pyproject.taskEnvironmentKey(withRequests), Pyproject.taskEnvironmentKey(withPillow))
  }

  @Test
  fun `taskEnvironmentKey differs when catalog version changes`() {
    val older = pyproject("torch==2.10.0")
    val newer = pyproject("torch==2.11.0")

    assertNotEquals(Pyproject.taskEnvironmentKey(older), Pyproject.taskEnvironmentKey(newer))
  }

  @Test
  fun `taskEnvironmentKey is same for whitespace-variant pyprojects with identical deps`() {
    val a = pyproject("  torch == 2.11.0  ")
    val b = pyproject("torch==2.11.0")

    assertEquals(Pyproject.taskEnvironmentKey(a), Pyproject.taskEnvironmentKey(b))
  }
}
