package org.jetbrains.ifed.assigner.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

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
}