package org.jetbrains.ifed.agent.hive

import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Unit tests for parseAgents(), covering:
 * - Basic parsing with `values`
 * - instances: N expansion
 * - split: true/false behavior
 * - Mutual exclusivity validation
 * - Format inference from path extension
 * - Error cases
 */
class ParseAgentsTest {

  private fun parseYaml(yaml: String): List<HiveAgentConfig> {
    return parseAgents(ByteArrayInputStream(yaml.trimIndent().toByteArray(Charsets.UTF_8)))
  }

  // --- Basic happy path ---

  @Test
  fun `parses single agent with values dataset`() {
    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        datasets:
          - name: train
            schema:
              count: int32
            values:
              - count: 1
              - count: 2
    """

    val configs = parseYaml(yaml)

    assertEquals(1, configs.size)
    assertEquals("1.0.0", configs[0].version)
    assertEquals("test/pop", configs[0].population)
    assertEquals(1, configs[0].datasets.size)
    assertEquals("train", configs[0].datasets[0].name)
    assertEquals(2, configs[0].datasets[0].records.size)
  }

  @Test
  fun `uses default version 1_0_0 when version is missing`() {
    val yaml = """
      - population: "test/pop"
        datasets:
          - name: ds
            schema:
              x: int32
            values:
              - x: 1
    """

    val configs = parseYaml(yaml)

    assertEquals("1.0.0", configs[0].version)
  }

  @Test
  fun `uses default population slash when population is missing`() {
    val yaml = """
      - version: "2.0.0"
        datasets:
          - name: ds
            schema:
              x: int32
            values:
              - x: 1
    """

    val configs = parseYaml(yaml)

    assertEquals("/", configs[0].population)
  }

  @Test
  fun `parses multiple agent specs`() {
    val yaml = """
      - version: "1.0.0"
        population: "pop/a"
        datasets:
          - name: ds
            schema:
              x: int32
            values:
              - x: 1
      - version: "2.0.0"
        population: "pop/b"
        datasets:
          - name: ds2
            schema:
              y: int32
            values:
              - y: 10
    """

    val configs = parseYaml(yaml)

    assertEquals(2, configs.size)
    assertEquals("pop/a", configs[0].population)
    assertEquals("pop/b", configs[1].population)
  }

  @Test
  fun `parses agent with no datasets`() {
    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
    """

    val configs = parseYaml(yaml)

    assertEquals(1, configs.size)
    assertTrue(configs[0].datasets.isEmpty())
  }

  // --- instances: N expansion ---

  @Test
  fun `instances 1 produces one config (same as default)`() {
    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        instances: 1
        datasets:
          - name: ds
            schema:
              x: int32
            values:
              - x: 1
              - x: 2
    """

    val configs = parseYaml(yaml)

    assertEquals(1, configs.size)
  }

  @Test
  fun `instances 3 produces three configs`() {
    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        instances: 3
        datasets:
          - name: ds
            schema:
              x: int32
            values:
              - x: 1
              - x: 2
              - x: 3
    """

    val configs = parseYaml(yaml)

    assertEquals(3, configs.size)
    configs.forEach { config ->
      assertEquals("1.0.0", config.version)
      assertEquals("test/pop", config.population)
    }
  }

  @Test
  fun `instances N without split gives full dataset to each instance`() {
    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        instances: 3
        split: false
        datasets:
          - name: ds
            schema:
              x: int32
            values:
              - x: 1
              - x: 2
              - x: 3
              - x: 4
    """

    val configs = parseYaml(yaml)

    assertEquals(3, configs.size)
    configs.forEach { config ->
      assertEquals(4, config.datasets[0].records.size, "Each instance should have all 4 records")
    }
  }

  // --- split: true partitioning ---

  @Test
  fun `split true partitions records evenly across instances`() {
    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        instances: 3
        split: true
        datasets:
          - name: ds
            schema:
              x: int32
            values:
              - x: 1
              - x: 2
              - x: 3
              - x: 4
              - x: 5
              - x: 6
    """

    val configs = parseYaml(yaml)

    assertEquals(3, configs.size)
    assertEquals(2, configs[0].datasets[0].records.size)
    assertEquals(2, configs[1].datasets[0].records.size)
    assertEquals(2, configs[2].datasets[0].records.size)
  }

  @Test
  fun `split true partitions cover all records without overlap`() {
    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        instances: 3
        split: true
        datasets:
          - name: ds
            schema:
              x: int32
            values:
              - x: 10
              - x: 20
              - x: 30
              - x: 40
              - x: 50
              - x: 60
    """

    val configs = parseYaml(yaml)

    val allValues = configs.flatMap { it.datasets[0].records }.map { it["x"] }
    assertEquals(6, allValues.size)
    assertEquals(listOf(10, 20, 30, 40, 50, 60), allValues)
  }

  @Test
  fun `split true with uneven records distributes remainder to last instances`() {
    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        instances: 3
        split: true
        datasets:
          - name: ds
            schema:
              x: int32
            values:
              - x: 1
              - x: 2
              - x: 3
              - x: 4
              - x: 5
    """

    val configs = parseYaml(yaml)

    assertEquals(3, configs.size)
    val totalRecords = configs.sumOf { it.datasets[0].records.size }
    assertEquals(5, totalRecords, "All records should be distributed across instances")
  }

  @Test
  fun `split true gives distinct non-overlapping slices to each instance`() {
    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        instances: 2
        split: true
        datasets:
          - name: ds
            schema:
              x: int32
            values:
              - x: 1
              - x: 2
              - x: 3
              - x: 4
    """

    val configs = parseYaml(yaml)

    val records0 = configs[0].datasets[0].records.map { it["x"] }
    val records1 = configs[1].datasets[0].records.map { it["x"] }
    val overlap = records0.intersect(records1.toSet())
    assertTrue(overlap.isEmpty(), "Partitions should not overlap")
  }

  // --- Mutual exclusivity validation ---

  @Test
  fun `throws when no source is specified for dataset`() {
    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        datasets:
          - name: ds
            schema:
              x: int32
    """

    val ex = assertThrows<IllegalStateException> {
      parseYaml(yaml)
    }
    assertTrue(ex.message.orEmpty().contains("ds"))
  }

  @Test
  fun `throws when both values and path are specified`() {
    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        datasets:
          - name: ds
            schema:
              x: int32
            values:
              - x: 1
            path: /some/path.safetensors
    """

    val ex = assertThrows<IllegalStateException> {
      parseYaml(yaml)
    }
    assertTrue(ex.message.orEmpty().contains("ds"))
  }

  @Test
  fun `throws when both values and url are specified`() {
    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        datasets:
          - name: ds
            schema:
              x: int32
            values:
              - x: 1
            url: "http://example.com/data.safetensors"
    """

    val ex = assertThrows<IllegalStateException> {
      parseYaml(yaml)
    }
    assertTrue(ex.message.orEmpty().contains("ds"))
  }

  @Test
  fun `throws when instances is less than 1`() {
    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        instances: 0
        datasets:
          - name: ds
            schema:
              x: int32
            values:
              - x: 1
    """

    assertThrows<IllegalArgumentException> {
      parseYaml(yaml)
    }
  }

  @Test
  fun `throws when dataset schema is empty`() {
    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        datasets:
          - name: ds
            schema: {}
            values:
              - x: 1
    """

    assertThrows<IllegalArgumentException> {
      parseYaml(yaml)
    }
  }

  // --- path + format: safetensors ---

  @Test
  fun `reads safetensors dataset from path with explicit format`(@TempDir tempDir: Path) {
    // Write a minimal safetensors file
    val safetensorsPath = tempDir.resolve("data.safetensors")
    val data = buildSafetensors(
      "label" to Pair("I32", intArrayOf(7, 8, 9))
    )
    Files.write(safetensorsPath, data)

    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        datasets:
          - name: ds
            schema:
              label: int32
            path: "${safetensorsPath.toAbsolutePath()}"
            format: safetensors
    """

    val configs = parseYaml(yaml)

    assertEquals(1, configs.size)
    assertEquals(3, configs[0].datasets[0].records.size)
    assertEquals(7, configs[0].datasets[0].records[0]["label"])
    assertEquals(8, configs[0].datasets[0].records[1]["label"])
    assertEquals(9, configs[0].datasets[0].records[2]["label"])
  }

  @Test
  fun `infers safetensors format from path extension`(@TempDir tempDir: Path) {
    val safetensorsPath = tempDir.resolve("data.safetensors")
    val data = buildSafetensors(
      "x" to Pair("I32", intArrayOf(42))
    )
    Files.write(safetensorsPath, data)

    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        datasets:
          - name: ds
            schema:
              x: int32
            path: "${safetensorsPath.toAbsolutePath()}"
    """

    val configs = parseYaml(yaml)

    assertEquals(1, configs[0].datasets[0].records.size)
    assertEquals(42, configs[0].datasets[0].records[0]["x"])
  }

  @Test
  fun `throws when path has unknown format and no explicit format`(@TempDir tempDir: Path) {
    val csvPath = tempDir.resolve("data.csv")
    Files.writeString(csvPath, "x\n1\n2\n")

    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        datasets:
          - name: ds
            schema:
              x: int32
            path: "${csvPath.toAbsolutePath()}"
    """

    assertThrows<IllegalStateException> {
      parseYaml(yaml)
    }
  }

  // --- Chronicle Queue (ifed format) ---

  private fun createChronicleQueueDataset(
    baseDir: Path,
    datasetName: String,
    schema: Map<String, String>,
    records: List<Map<String, Any>>
  ) {
    val version = DatasetIdentity.computeVersion(schema)
    val identity = DatasetIdentity(datasetName, version)
    val metadata = DatasetMetadata(identity, RetentionPolicy(), schema)
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(baseDir))
    storage.use { s ->
      val writer = s.openToWrite(metadata)
      writer.use { w ->
        runBlocking {
          records.forEach { w.write(DatasetRecord(it)) }
        }
      }
    }
  }

  @Test
  fun `reads ifed format dataset from chronicle queue directory`(@TempDir tempDir: Path) {
    val schema = mapOf("count" to "kotlin.Int", "value" to "kotlin.Float")
    createChronicleQueueDataset(
      tempDir, "train", schema,
      listOf(
        mapOf("count" to 1, "value" to 1.5f),
        mapOf("count" to 2, "value" to 2.5f),
        mapOf("count" to 3, "value" to 3.5f),
      )
    )

    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        datasets:
          - name: train
            schema:
              count: kotlin.Int
              value: kotlin.Float
            path: "${tempDir.toAbsolutePath()}"
            format: ifed
    """

    val configs = parseYaml(yaml)

    assertEquals(1, configs.size)
    assertEquals(3, configs[0].datasets[0].records.size)
    assertEquals(1, configs[0].datasets[0].records[0]["count"])
    assertEquals(2, configs[0].datasets[0].records[1]["count"])
    assertEquals(3, configs[0].datasets[0].records[2]["count"])
  }

  @Test
  fun `infers ifed format for directory path without extension`(@TempDir tempDir: Path) {
    val schema = mapOf("x" to "kotlin.Int")
    createChronicleQueueDataset(
      tempDir, "ds", schema,
      listOf(mapOf("x" to 42))
    )

    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        datasets:
          - name: ds
            schema:
              x: kotlin.Int
            path: "${tempDir.toAbsolutePath()}"
    """

    val configs = parseYaml(yaml)

    assertEquals(1, configs[0].datasets[0].records.size)
    assertEquals(42, configs[0].datasets[0].records[0]["x"])
  }

  @Test
  fun `reads ifed format with instances and split`(@TempDir tempDir: Path) {
    val schema = mapOf("id" to "kotlin.Int")
    createChronicleQueueDataset(
      tempDir, "ds", schema,
      listOf(
        mapOf("id" to 1),
        mapOf("id" to 2),
        mapOf("id" to 3),
        mapOf("id" to 4),
        mapOf("id" to 5),
        mapOf("id" to 6),
      )
    )

    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        instances: 3
        split: true
        datasets:
          - name: ds
            schema:
              id: kotlin.Int
            path: "${tempDir.toAbsolutePath()}"
            format: ifed
    """

    val configs = parseYaml(yaml)

    assertEquals(3, configs.size)
    // 6 records split across 3 instances = 2 each
    assertEquals(2, configs[0].datasets[0].records.size)
    assertEquals(2, configs[1].datasets[0].records.size)
    assertEquals(2, configs[2].datasets[0].records.size)
    // Verify all IDs are covered
    val allIds = configs.flatMap { it.datasets[0].records.map { r -> r["id"] } }
    assertEquals(listOf(1, 2, 3, 4, 5, 6), allIds)
  }

  // --- Helper to build minimal safetensors bytes ---

  private fun buildSafetensors(vararg tensors: Pair<String, Pair<String, IntArray>>): ByteArray {
    var offset = 0L
    val tensorEntries = tensors.joinToString(",") { (name, spec) ->
      val (dtype, values) = spec
      val byteCount = values.size * 4L
      val start = offset
      val end = start + byteCount
      offset = end
      """"$name":{"dtype":"$dtype","shape":[${values.size}],"data_offsets":[$start,$end]}"""
    }
    val headerJson = "{$tensorEntries}"
    val headerBytes = headerJson.toByteArray(Charsets.UTF_8)
    val totalDataBytes = tensors.sumOf { it.second.second.size * 4 }

    val buf = ByteBuffer.allocate(8 + headerBytes.size + totalDataBytes).order(ByteOrder.LITTLE_ENDIAN)
    buf.putLong(headerBytes.size.toLong())
    buf.put(headerBytes)
    tensors.forEach { (_, spec) ->
      spec.second.forEach { buf.putInt(it) }
    }
    return buf.array()
  }
}
