package org.jetbrains.ifed.assigner.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.stream.Stream

class IterationSearchTest {

  companion object {
    @JvmStatic
    fun expandCases(): Stream<Arguments> = Stream.of(
      // input, expected ancestor list (root → leaf)
      Arguments.of("/jetbrains/ij",   listOf("/", "/jetbrains", "/jetbrains/ij")),
      Arguments.of("/",               listOf("/")),
      Arguments.of("/jetbrains",      listOf("/", "/jetbrains")),
      Arguments.of("/a/b/c",          listOf("/", "/a", "/a/b", "/a/b/c")),
      // missing leading slash is tolerated
      Arguments.of("jetbrains/ij",    listOf("/", "/jetbrains", "/jetbrains/ij")),
      Arguments.of("jetbrains",       listOf("/", "/jetbrains")),
      // empty / trailing segments are stripped
      Arguments.of("/jetbrains//ij",  listOf("/", "/jetbrains", "/jetbrains/ij")),
      Arguments.of("/jetbrains/ij/",  listOf("/", "/jetbrains", "/jetbrains/ij")),
    )
  }

  @ParameterizedTest(name = "expandPopulation({0}) -> {1}")
  @MethodSource("expandCases")
  fun `expandPopulation produces ancestor chain`(input: String, expected: List<String>) {
    assertEquals(expected, IterationSearch.expandPopulation(input))
  }

  @Test
  fun `makeQuery with valid populations builds Population IN clause`() {
    val query = IterationSearch.makeQuery(listOf("/jetbrains", "/jetbrains/ij"))
    assertTrue(query.contains("Population IN ('/jetbrains', '/jetbrains/ij')"))
    assertTrue(query.contains("WorkflowType = 'FederatedIterationWorkflow'"))
  }

  @Test
  fun `makeQuery with empty populations omits Population clause`() {
    val query = IterationSearch.makeQuery(emptyList())
    assertTrue(!query.contains("Population"))
    assertTrue(query.contains("WorkflowType = 'FederatedIterationWorkflow'"))
  }

  @Test
  fun `makeQuery accepts populations with underscore and hyphen`() {
    val query = IterationSearch.makeQuery(listOf("/jet-brains/my_project"))
    assertTrue(query.contains("/jet-brains/my_project"))
  }

  // SQL-injection guard: each forbidden character must trigger IllegalArgumentException.
  // Parameterized so a future addition (e.g. NUL byte) only adds a row.
  @ParameterizedTest(name = "rejects population containing {0}")
  @ValueSource(strings = [
    "/jetbrains' OR 1=1 --",  // single quote
    "/jetbrains; DROP TABLE", // semicolon
    "/jetbrains()",           // parentheses
    "/jetbrains\\ij",         // backslash
  ])
  fun `makeQuery rejects population with forbidden characters`(injection: String) {
    assertThrows(IllegalArgumentException::class.java) {
      IterationSearch.makeQuery(listOf(injection))
    }
  }
}
