package org.jetbrains.ifed.agent.hive

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ShardingTest {

  private fun parseSharded(yaml: String, shardIndex: Int? = null): List<HiveAgentConfig> {
    return parseAgents(
      ByteArrayInputStream(yaml.trimIndent().toByteArray(Charsets.UTF_8)),
      shardIndex = shardIndex,
    )
  }

  // minimal inline values fixture so no network/GCS/parquet is touched
  private val singleEntry = """
    - version: "1.0.0"
      population: "pop/a"
      datasets:
        - name: Ds
          schema:
            x: int32
          values:
            - x: 1
  """

  // --- contract 1: unkeyed entry runs for every shardIndex and when unsharded ---

  @Test
  fun `unkeyed entry appears on shardIndex 0`() {
    val configs = parseSharded(singleEntry, shardIndex = 0)
    assertEquals(1, configs.size)
  }

  @Test
  fun `unkeyed entry appears on shardIndex 1`() {
    val configs = parseSharded(singleEntry, shardIndex = 1)
    assertEquals(1, configs.size)
  }

  @Test
  fun `unkeyed entry appears when unsharded shardIndex null`() {
    val configs = parseSharded(singleEntry, shardIndex = null)
    assertEquals(1, configs.size)
  }

  // --- contract 2: scalar shard key ACCEPT_SINGLE_VALUE_AS_ARRAY ---

  private val keyedScalar = """
    - version: "1.0.0"
      population: "pop/keyed"
      shard: 1
      datasets:
        - name: Ds
          schema:
            x: int32
          values:
            - x: 42
  """

  @Test
  fun `scalar shard key 1 present on shardIndex 1`() {
    val configs = parseSharded(keyedScalar, shardIndex = 1)
    assertEquals(1, configs.size)
    assertEquals("pop/keyed", configs[0].population)
  }

  @Test
  fun `scalar shard key 1 absent on shardIndex 0`() {
    val configs = parseSharded(keyedScalar, shardIndex = 0)
    assertTrue(configs.isEmpty())
  }

  @Test
  fun `scalar shard key 1 absent on shardIndex 2`() {
    val configs = parseSharded(keyedScalar, shardIndex = 2)
    assertTrue(configs.isEmpty())
  }

  @Test
  fun `scalar shard key 1 absent when unsharded shardIndex null`() {
    val configs = parseSharded(keyedScalar, shardIndex = null)
    assertTrue(configs.isEmpty())
  }

  // --- contract 3: list shard 0 and 2 runs on each listed shard only ---

  private val keyedList = """
    - version: "1.0.0"
      population: "pop/list"
      shard: [0, 2]
      datasets:
        - name: Ds
          schema:
            x: int32
          values:
            - x: 7
  """

  @Test
  fun `list shard 0 and 2 present on shardIndex 0`() {
    val configs = parseSharded(keyedList, shardIndex = 0)
    assertEquals(1, configs.size)
  }

  @Test
  fun `list shard 0 and 2 absent on shardIndex 1`() {
    val configs = parseSharded(keyedList, shardIndex = 1)
    assertTrue(configs.isEmpty())
  }

  @Test
  fun `list shard 0 and 2 present on shardIndex 2`() {
    val configs = parseSharded(keyedList, shardIndex = 2)
    assertEquals(1, configs.size)
  }

  @Test
  fun `list shard 0 and 2 absent when unsharded shardIndex null`() {
    val configs = parseSharded(keyedList, shardIndex = null)
    assertTrue(configs.isEmpty())
  }

  // --- contract 4: unsharded pod drops all keyed entries keeps unkeyed ---

  @Test
  fun `shardIndex null keeps unkeyed entry and drops shard 0 keyed entry`() {
    val yaml = """
      - version: "1.0.0"
        population: "pop/unkeyed"
        datasets:
          - name: Ds
            schema:
              x: int32
            values:
              - x: 1
      - version: "1.0.0"
        population: "pop/keyed"
        shard: 0
        datasets:
          - name: Ds
            schema:
              x: int32
            values:
              - x: 2
    """
    val configs = parseSharded(yaml, shardIndex = null)
    assertEquals(1, configs.size)
    assertEquals("pop/unkeyed", configs[0].population)
  }

  // --- contract 5: out-of-range non-matching pin silently yields no entry, no throw ---

  @Test
  fun `out-of-range shard pin 99 produces no entry on shardIndex 0 1 2`() {
    val yaml = """
      - version: "1.0.0"
        population: "pop/oor"
        shard: 99
        datasets:
          - name: Ds
            schema:
              x: int32
            values:
              - x: 5
    """
    for (idx in 0..2) {
      val configs = parseSharded(yaml, shardIndex = idx)
      assertTrue(configs.isEmpty(), "Expected empty on shardIndex=$idx but got ${configs.size}")
    }
  }

  // --- contract 6: disjoint and complete ---

  @Test
  fun `6 keyed entries each land on exactly one shardIndex with no overlap`() {
    val yaml = (0 until 6).joinToString("\n") { i ->
      """
      - version: "1.0.0"
        population: "pop/shard$i"
        shard: $i
        datasets:
          - name: Ds
            schema:
              x: int32
            values:
              - x: $i
      """.trimIndent()
    }

    val allKeyed = mutableListOf<String>()
    for (idx in 0 until 6) {
      val configs = parseSharded(yaml, shardIndex = idx)
      assertEquals(1, configs.size, "shardIndex=$idx should have exactly 1 keyed entry")
      assertEquals("pop/shard$idx", configs[0].population)
      allKeyed += configs[0].population
    }
    // union of all keyed entries covers all 6 distinct populations
    assertEquals(6, allKeyed.toSet().size)
  }

  @Test
  fun `unkeyed entry appears on every shardIndex alongside disjoint keyed entries`() {
    val yaml = """
      - version: "1.0.0"
        population: "pop/common"
        datasets:
          - name: Ds
            schema:
              x: int32
            values:
              - x: 99
      - version: "1.0.0"
        population: "pop/shard0"
        shard: 0
        datasets:
          - name: Ds
            schema:
              x: int32
            values:
              - x: 0
      - version: "1.0.0"
        population: "pop/shard1"
        shard: 1
        datasets:
          - name: Ds
            schema:
              x: int32
            values:
              - x: 1
    """
    val configs0 = parseSharded(yaml, shardIndex = 0)
    val configs1 = parseSharded(yaml, shardIndex = 1)

    assertTrue(configs0.any { it.population == "pop/common" })
    assertTrue(configs1.any { it.population == "pop/common" })
    // keyed entries are disjoint
    assertTrue(configs0.any { it.population == "pop/shard0" })
    assertTrue(configs0.none { it.population == "pop/shard1" })
    assertTrue(configs1.any { it.population == "pop/shard1" })
    assertTrue(configs1.none { it.population == "pop/shard0" })
  }

  // --- contract 7: negative shardIndex throws ---

  @Test
  fun `negative shardIndex throws IllegalArgumentException`() {
    assertThrows<IllegalArgumentException> {
      parseSharded(singleEntry, shardIndex = -1)
    }
  }
}
