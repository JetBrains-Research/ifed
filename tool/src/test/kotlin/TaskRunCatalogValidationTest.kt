package org.jetbrains.ifed.tool

import org.jetbrains.ifed.engine.pytorch.common.DependencySpec
import org.jetbrains.ifed.engine.pytorch.common.Pyproject
import org.jetbrains.ifed.engine.pytorch.common.TaskDependencies
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

class TaskRunCatalogValidationTest {

  private val catalog = mapOf("torch" to "2.11.0", "numpy" to "2.4.4")

  @Test
  fun `exact match passes`() {
    val deps = TaskDependencies(
      catalogPins = mapOf("torch" to "==2.11.0", "numpy" to "==2.4.4"),
      extras = emptyList(),
    )
    Pyproject.validateAgainstCatalog(deps, catalog, "prod")
  }

  @Test
  fun `missing pin throws with server alias and sync suggestion`() {
    val deps = TaskDependencies(
      catalogPins = mapOf("torch" to "==2.11.0"),
      extras = emptyList(),
    )
    val ex = assertFailsWith<IllegalStateException> {
      Pyproject.validateAgainstCatalog(deps, catalog, "stgn")
    }
    assertContains(ex.message!!, "numpy")
    assertContains(ex.message!!, "stgn")
    assertContains(ex.message!!, "ifed task sync")
  }

  @Test
  fun `version mismatch throws with server alias and sync suggestion`() {
    val deps = TaskDependencies(
      catalogPins = mapOf("torch" to "==2.10.0", "numpy" to "==2.4.4"),
      extras = emptyList(),
    )
    val ex = assertFailsWith<IllegalStateException> {
      Pyproject.validateAgainstCatalog(deps, catalog, "prod")
    }
    assertContains(ex.message!!, "torch")
    assertContains(ex.message!!, "prod")
    assertContains(ex.message!!, "ifed task sync")
  }

  @Test
  fun `extra shadowing catalog throws`() {
    val torchSpec = DependencySpec("torch", "==2.11.0", "torch==2.11.0")
    val deps = TaskDependencies(
      catalogPins = mapOf("numpy" to "==2.4.4"),
      extras = listOf(torchSpec),
    )
    val ex = assertFailsWith<IllegalStateException> {
      Pyproject.validateAgainstCatalog(deps, catalog, "prod")
    }
    assertContains(ex.message!!, "torch")
  }

  @Test
  fun `loose constraint rejects`() {
    val deps = TaskDependencies(
      catalogPins = mapOf("torch" to ">=2.11.0", "numpy" to "==2.4.4"),
      extras = emptyList(),
    )
    val ex = assertFailsWith<IllegalStateException> {
      Pyproject.validateAgainstCatalog(deps, catalog, "prod")
    }
    assertContains(ex.message!!, "torch")
    assertContains(ex.message!!, "ifed task sync")
  }

  @Test
  fun `empty catalog and empty deps passes`() {
    val deps = TaskDependencies(catalogPins = emptyMap(), extras = emptyList())
    Pyproject.validateAgainstCatalog(deps, emptyMap(), "prod")
  }
}
