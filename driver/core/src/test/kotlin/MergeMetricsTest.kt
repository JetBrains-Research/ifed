package org.jetbrains.ifed.driver.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Method

class MergeMetricsTest {

  // Access private mergeMetrics via reflection — avoids touching production code.
  private fun mergeMetrics(
    prepare: Map<String, Double>,
    aggregate: Map<String, Double>,
    finalize: Map<String, Double>,
  ): Map<String, Double> {
    val method: Method = FederatedIterationWorkflowImpl::class.java
      .getDeclaredMethod("mergeMetrics", Map::class.java, Map::class.java, Map::class.java)
    method.isAccessible = true
    @Suppress("UNCHECKED_CAST")
    return method.invoke(FederatedIterationWorkflowImpl(), prepare, aggregate, finalize) as Map<String, Double>
  }

  // ── unique keys across all three phases stay bare ────────────────────────

  @Test
  fun `unique key in prepare stays bare`() {
    val result = mergeMetrics(
      prepare = mapOf("loss" to 1.0),
      aggregate = emptyMap(),
      finalize = emptyMap(),
    )
    assertEquals(mapOf("loss" to 1.0), result)
  }

  @Test
  fun `unique keys across three phases all stay bare`() {
    val result = mergeMetrics(
      prepare = mapOf("a" to 1.0),
      aggregate = mapOf("b" to 2.0),
      finalize = mapOf("c" to 3.0),
    )
    assertEquals(mapOf("a" to 1.0, "b" to 2.0, "c" to 3.0), result)
  }

  // ── collision: key in >1 phase gets phase prefix ─────────────────────────

  @Test
  fun `key present in prepare and aggregate gets phase prefix`() {
    val result = mergeMetrics(
      prepare = mapOf("loss" to 1.0),
      aggregate = mapOf("loss" to 0.5),
      finalize = emptyMap(),
    )
    assertTrue("prepare.loss" in result, "Expected prepare.loss")
    assertTrue("aggregate.loss" in result, "Expected aggregate.loss")
    assertTrue("loss" !in result, "Expected bare loss to be absent")
    assertEquals(1.0, result["prepare.loss"])
    assertEquals(0.5, result["aggregate.loss"])
  }

  @Test
  fun `key present in all three phases gets prefixes for every phase`() {
    val result = mergeMetrics(
      prepare = mapOf("x" to 1.0),
      aggregate = mapOf("x" to 2.0),
      finalize = mapOf("x" to 3.0),
    )
    assertEquals(1.0, result["prepare.x"])
    assertEquals(2.0, result["aggregate.x"])
    assertEquals(3.0, result["finalize.x"])
    assertTrue("x" !in result)
  }

  @Test
  fun `key present in prepare and finalize but not aggregate gets phase prefixes`() {
    val result = mergeMetrics(
      prepare = mapOf("score" to 0.1),
      aggregate = emptyMap(),
      finalize = mapOf("score" to 0.9),
    )
    assertEquals(0.1, result["prepare.score"])
    assertEquals(0.9, result["finalize.score"])
    assertTrue("score" !in result)
  }

  // ── mixed: some keys collide, some don't ─────────────────────────────────

  @Test
  fun `non-colliding and colliding keys coexist correctly`() {
    val result = mergeMetrics(
      prepare = mapOf("loss" to 1.0, "unique_prep" to 5.0),
      aggregate = mapOf("loss" to 0.8),
      finalize = mapOf("unique_fin" to 9.0),
    )
    assertEquals(1.0, result["prepare.loss"])
    assertEquals(0.8, result["aggregate.loss"])
    assertEquals(5.0, result["unique_prep"])
    assertEquals(9.0, result["unique_fin"])
    assertTrue("loss" !in result)
  }

  // ── all empty ─────────────────────────────────────────────────────────────

  @Test
  fun `all empty inputs returns empty map`() {
    val result = mergeMetrics(emptyMap(), emptyMap(), emptyMap())
    assertTrue(result.isEmpty())
  }
}
