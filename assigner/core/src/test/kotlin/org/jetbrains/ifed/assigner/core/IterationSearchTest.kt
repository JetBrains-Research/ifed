package org.jetbrains.ifed.assigner.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

@Tag("unit")
class IterationSearchTest {

  @Test
  fun `expandPopulation with jetbrains ij path`() {
    val result = IterationSearch.expandPopulation("/jetbrains/ij")
    assertEquals(listOf("/", "/jetbrains", "/jetbrains/ij"), result)
  }

  @Test
  fun `expandPopulation with root only`() {
    val result = IterationSearch.expandPopulation("/")
    assertEquals(listOf("/"), result)
  }

  @Test
  fun `expandPopulation with single segment`() {
    val result = IterationSearch.expandPopulation("/jetbrains")
    assertEquals(listOf("/", "/jetbrains"), result)
  }

  @Test
  fun `expandPopulation with three segments`() {
    val result = IterationSearch.expandPopulation("/a/b/c")
    assertEquals(listOf("/", "/a", "/a/b", "/a/b/c"), result)
  }

  @Test
  fun `expandPopulation without leading slash`() {
    val result = IterationSearch.expandPopulation("jetbrains/ij")
    assertEquals(listOf("/", "/jetbrains", "/jetbrains/ij"), result)
  }

  @Test
  fun `expandPopulation with single segment without leading slash`() {
    val result = IterationSearch.expandPopulation("jetbrains")
    assertEquals(listOf("/", "/jetbrains"), result)
  }

  @Test
  fun `expandPopulation with empty segments in path`() {
    val result = IterationSearch.expandPopulation("/jetbrains//ij")
    assertEquals(listOf("/", "/jetbrains", "/jetbrains/ij"), result)
  }

  @Test
  fun `expandPopulation with trailing slash`() {
    val result = IterationSearch.expandPopulation("/jetbrains/ij/")
    assertEquals(listOf("/", "/jetbrains", "/jetbrains/ij"), result)
  }

  @Test
  fun `makeQuery with valid populations`() {
    val query = IterationSearch.makeQuery(listOf("/jetbrains", "/jetbrains/ij"))
    assertTrue(query.contains("Population IN ('/jetbrains', '/jetbrains/ij')"))
    assertTrue(query.contains("WorkflowType = 'FederatedIterationWorkflow'"))
  }

  @Test
  fun `makeQuery with empty populations`() {
    val query = IterationSearch.makeQuery(emptyList())
    assertTrue(!query.contains("Population"))
    assertTrue(query.contains("WorkflowType = 'FederatedIterationWorkflow'"))
  }

  @Test
  fun `makeQuery with population containing underscore and hyphen`() {
    val query = IterationSearch.makeQuery(listOf("/jet-brains/my_project"))
    assertTrue(query.contains("/jet-brains/my_project"))
  }

  @Test
  fun `makeQuery rejects population with single quote`() {
    assertThrows(IllegalArgumentException::class.java) {
      IterationSearch.makeQuery(listOf("/jetbrains' OR 1=1 --"))
    }
  }

  @Test
  fun `makeQuery rejects population with semicolon`() {
    assertThrows(IllegalArgumentException::class.java) {
      IterationSearch.makeQuery(listOf("/jetbrains; DROP TABLE"))
    }
  }

  @Test
  fun `makeQuery rejects population with parentheses`() {
    assertThrows(IllegalArgumentException::class.java) {
      IterationSearch.makeQuery(listOf("/jetbrains()"))
    }
  }

  @Test
  fun `makeQuery rejects population with backslash`() {
    assertThrows(IllegalArgumentException::class.java) {
      IterationSearch.makeQuery(listOf("/jetbrains\\ij"))
    }
  }
}
