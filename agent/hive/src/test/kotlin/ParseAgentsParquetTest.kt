package org.jetbrains.ifed.agent.hive

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Tests covering parquet format support in AgentHiveControl:
 * - inferFormat() detects .parquet extension (tested via parseAgents)
 * - readFromPath() delegates to ParquetReader for "parquet" format
 * - End-to-end: parseAgents YAML with path pointing to a .parquet file
 */
class ParseAgentsParquetTest {

  private fun parseYaml(yaml: String): List<HiveAgentConfig> {
    return parseAgents(ByteArrayInputStream(yaml.trimIndent().toByteArray(Charsets.UTF_8)))
  }

  @Test
  fun `infers parquet format from dot parquet extension`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("data.parquet")
    writeParquet(file) {
      intField("count")
      row("count" to 1)
      row("count" to 2)
      row("count" to 3)
    }

    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        datasets:
          - name: ds
            schema:
              count: int32
            path: "${file.toAbsolutePath()}"
    """

    val configs = parseYaml(yaml)

    assertEquals(1, configs.size)
    assertEquals(3, configs[0].datasets[0].records.size)
  }

  @Test
  fun `explicit format parquet overrides extension inference`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("data.parquet")
    writeParquet(file) {
      intField("x")
      row("x" to 7)
      row("x" to 8)
    }

    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        datasets:
          - name: ds
            schema:
              x: int32
            path: "${file.toAbsolutePath()}"
            format: parquet
    """

    val configs = parseYaml(yaml)

    assertEquals(2, configs[0].datasets[0].records.size)
    assertEquals(7, configs[0].datasets[0].records[0]["x"])
    assertEquals(8, configs[0].datasets[0].records[1]["x"])
  }

  @Test
  fun `reads empty parquet file via parseAgents returns zero records`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("empty.parquet")
    writeParquet(file) {
      intField("x")
    }

    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        datasets:
          - name: ds
            schema:
              x: int32
            path: "${file.toAbsolutePath()}"
            format: parquet
    """

    val configs = parseYaml(yaml)

    assertTrue(configs[0].datasets[0].records.isEmpty())
  }

  @Test
  fun `parquet dataset with instances and split partitions records`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("split.parquet")
    writeParquet(file) {
      intField("id")
      for (i in 1..6) row("id" to i)
    }

    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        instances: 3
        split: true
        datasets:
          - name: ds
            schema:
              id: int32
            path: "${file.toAbsolutePath()}"
            format: parquet
    """

    val configs = parseYaml(yaml)

    assertEquals(3, configs.size)
    val allIds = configs.flatMap { it.datasets[0].records.map { r -> r["id"] } }
    assertEquals(6, allIds.size)
    assertEquals(listOf(1, 2, 3, 4, 5, 6), allIds)
  }

  @Test
  fun `parquet dataset with instances and no split gives full data to each instance`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("nosplit.parquet")
    writeParquet(file) {
      intField("val")
      row("val" to 10)
      row("val" to 20)
      row("val" to 30)
    }

    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        instances: 2
        split: false
        datasets:
          - name: ds
            schema:
              val: int32
            path: "${file.toAbsolutePath()}"
            format: parquet
    """

    val configs = parseYaml(yaml)

    assertEquals(2, configs.size)
    assertEquals(3, configs[0].datasets[0].records.size)
    assertEquals(3, configs[1].datasets[0].records.size)
  }

  @Test
  fun `throws when format is parquet but path does not exist`(@TempDir tempDir: Path) {
    val missingFile = tempDir.resolve("missing.parquet")

    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        datasets:
          - name: ds
            schema:
              x: int32
            path: "${missingFile.toAbsolutePath()}"
            format: parquet
    """

    assertThrows<Exception> {
      parseYaml(yaml)
    }
  }

  @Test
  fun `throws for unsupported format value`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("data.parquet")
    writeParquet(file) {
      intField("x")
      row("x" to 1)
    }

    val yaml = """
      - version: "1.0.0"
        population: "test/pop"
        datasets:
          - name: ds
            schema:
              x: int32
            path: "${file.toAbsolutePath()}"
            format: jsonl
    """

    val ex = assertThrows<IllegalStateException> {
      parseYaml(yaml)
    }
    assertTrue(ex.message.orEmpty().contains("unsupported format"))
  }
}
