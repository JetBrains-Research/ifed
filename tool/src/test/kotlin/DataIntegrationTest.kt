package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.dataset.common.DatasetYamlSpec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

class DataIntegrationTest {
  @TempDir
  lateinit var tempDir: Path

  private val yaml = ObjectMapper(YAMLFactory()).registerKotlinModule()

  private fun writeSpecFile(spec: DatasetYamlSpec, fileName: String = "dataset.yaml"): Path {
    val file = tempDir.resolve(fileName).toFile()
    yaml.writeValue(file, spec)
    return file.toPath()
  }

  private fun createFromSpec(specPath: Path, storeDir: Path) {
    val spec = yaml.readValue(specPath.toFile(), DatasetYamlSpec::class.java)
    createDataset(spec, storeDir)
  }

  @Test
  fun `full pipeline - spec to set to list to info`() {
    val storeDir = tempDir.resolve("store")

    val spec = DatasetYamlSpec(
      name = "sensor-data",
      schema = mapOf("timestamp" to "Long", "temperature" to "Float", "label" to "String"),
      retention = DatasetYamlSpec.RetentionSpec(maxSizeBytes = 1048576L),
    )
    createFromSpec(writeSpecFile(spec), storeDir)

    val listed = listDatasets(storeDir)
    assertEquals(1, listed.size)
    val listedMeta = listed[0]
    assertEquals("sensor-data", listedMeta.id.name)
    assertEquals(
      mapOf("timestamp" to "kotlin.Long", "temperature" to "kotlin.Float", "label" to "kotlin.String"),
      listedMeta.fields,
    )
    assertEquals(1048576L, listedMeta.retention.maxSizeBytes)

    val versionDir = storeDir.resolve("sensor-data").resolve(listedMeta.id.version)
    assertTrue(versionDir.exists(), "Version directory must exist after dataset creation")

    val (infoMeta, recordCount) = runBlocking { readDatasetInfo(versionDir) }
    assertEquals("sensor-data", infoMeta.id.name)
    assertEquals(listedMeta.id.version, infoMeta.id.version)
    assertEquals(0L, recordCount)
  }

  @Test
  fun `multiple datasets - list shows all`() {
    val storeDir = tempDir.resolve("multi-store")

    val spec1 = DatasetYamlSpec(
      name = "images",
      schema = mapOf("path" to "String", "width" to "Int", "height" to "Int"),
    )
    val spec2 = DatasetYamlSpec(
      name = "labels",
      schema = mapOf("image_id" to "Int", "class_name" to "String"),
    )
    val spec3 = DatasetYamlSpec(
      name = "metrics",
      schema = mapOf("step" to "Long", "loss" to "Double", "accuracy" to "Double"),
    )

    createFromSpec(writeSpecFile(spec1, "images.yaml"), storeDir)
    createFromSpec(writeSpecFile(spec2, "labels.yaml"), storeDir)
    createFromSpec(writeSpecFile(spec3, "metrics.yaml"), storeDir)

    val listed = listDatasets(storeDir).sortedBy { it.id.name }

    assertEquals(3, listed.size)
    assertEquals("images", listed[0].id.name)
    assertEquals("labels", listed[1].id.name)
    assertEquals("metrics", listed[2].id.name)
  }

  @Test
  fun `info with records - shows correct count after writing`() {
    val storeDir = tempDir.resolve("records-store")

    val spec = DatasetYamlSpec(
      name = "training-samples",
      schema = mapOf("id" to "Int", "value" to "Float"),
    )
    createFromSpec(writeSpecFile(spec), storeDir)

    val listedMeta = listDatasets(storeDir).single()
    val ctx = ChronicleQueueDatasetStorageContext(datastoreDir = storeDir)

    ChronicleQueueDatasetStorage(ctx).use { storage ->
      storage.openToWrite(listedMeta).use { writer ->
        runBlocking {
          repeat(5) { i ->
            writer.write(DatasetRecord(mapOf("id" to i, "value" to i.toFloat() * 0.1f)))
          }
        }
      }
    }

    val versionDir = storeDir.resolve(listedMeta.id.name).resolve(listedMeta.id.version)
    val (infoMeta, recordCount) = runBlocking { readDatasetInfo(versionDir) }

    assertEquals("training-samples", infoMeta.id.name)
    assertEquals(5L, recordCount)
  }

  @Test
  fun `version is deterministic - same fields produce same version`() {
    val storeDir1 = tempDir.resolve("version-store-1")
    val storeDir2 = tempDir.resolve("version-store-2")

    val spec = DatasetYamlSpec(
      name = "fixed-schema",
      schema = mapOf("x" to "Double", "y" to "Double"),
    )

    createFromSpec(writeSpecFile(spec, "schema1.yaml"), storeDir1)
    createFromSpec(writeSpecFile(spec, "schema2.yaml"), storeDir2)

    val version1 = listDatasets(storeDir1).single().id.version
    val version2 = listDatasets(storeDir2).single().id.version

    assertEquals(version1, version2, "Version hash must be identical for identical field schemas")
  }

  @Test
  fun `version changes when fields change`() {
    val storeDir = tempDir.resolve("schema-change-store")

    val specV1 = DatasetYamlSpec(name = "evolving", schema = mapOf("id" to "Int"))
    val specV2 = DatasetYamlSpec(name = "evolving", schema = mapOf("id" to "Int", "extra" to "String"))

    createFromSpec(writeSpecFile(specV1, "v1.yaml"), storeDir)
    createFromSpec(writeSpecFile(specV2, "v2.yaml"), storeDir)

    val listed = listDatasets(storeDir).filter { it.id.name == "evolving" }
    assertEquals(2, listed.size, "Two schema versions must produce two distinct version directories")
    assertEquals(2, listed.map { it.id.version }.toSet().size, "The two versions must be distinct")
  }

  @Test
  fun `retention policy is round-tripped through store`() {
    val storeDir = tempDir.resolve("retention-store")

    val spec = DatasetYamlSpec(
      name = "bounded",
      schema = mapOf("data" to "String"),
      retention = DatasetYamlSpec.RetentionSpec(
        maxSizeBytes = 52428800L,
        maxAgeHours = 48L,
        maxWriteRpm = 120L,
      ),
    )
    createFromSpec(writeSpecFile(spec), storeDir)

    val listedMeta = listDatasets(storeDir).single()

    assertEquals(52428800L, listedMeta.retention.maxSizeBytes)
    assertEquals(48.hours, listedMeta.retention.maxAge)
    assertEquals(120L, listedMeta.retention.maxWriteRpm)
  }

  @Test
  fun `info meta matches list meta for same dataset`() {
    val storeDir = tempDir.resolve("consistency-store")

    val spec = DatasetYamlSpec(
      name = "consistency-check",
      schema = mapOf("feature" to "Float", "target" to "Int"),
      retention = DatasetYamlSpec.RetentionSpec(maxSizeBytes = 2097152L),
    )
    createFromSpec(writeSpecFile(spec), storeDir)

    val listedMeta = listDatasets(storeDir).single()
    val versionDir = storeDir.resolve(listedMeta.id.name).resolve(listedMeta.id.version)
    val (infoMeta, _) = runBlocking { readDatasetInfo(versionDir) }

    assertEquals(listedMeta.id.name, infoMeta.id.name)
    assertEquals(listedMeta.id.version, infoMeta.id.version)
    assertEquals(listedMeta.fields, infoMeta.fields)
    assertEquals(listedMeta.retention, infoMeta.retention)
  }

  @Test
  fun `list returns empty when store directory does not exist`() {
    val nonExistentStore = tempDir.resolve("no-such-store")
    assertTrue(listDatasets(nonExistentStore).isEmpty(), "Listing a non-existent store must return an empty list")
  }

  @Test
  fun `short type names are canonicalized before storing`() {
    val storeDir = tempDir.resolve("types-store")

    val spec = DatasetYamlSpec(
      name = "all-primitives",
      schema = mapOf(
        "a" to "Int", "b" to "Long", "c" to "Float",
        "d" to "Double", "e" to "String", "f" to "Boolean",
      ),
    )
    createFromSpec(writeSpecFile(spec), storeDir)

    val listedMeta = listDatasets(storeDir).single()

    assertEquals("kotlin.Int", listedMeta.fields["a"])
    assertEquals("kotlin.Long", listedMeta.fields["b"])
    assertEquals("kotlin.Float", listedMeta.fields["c"])
    assertEquals("kotlin.Double", listedMeta.fields["d"])
    assertEquals("kotlin.String", listedMeta.fields["e"])
    assertEquals("kotlin.Boolean", listedMeta.fields["f"])
  }

  @Test
  fun `info shows zero record count for freshly created empty dataset`() {
    val storeDir = tempDir.resolve("empty-info-store")

    val spec = DatasetYamlSpec(name = "empty-dataset", schema = mapOf("value" to "Double"))
    createFromSpec(writeSpecFile(spec), storeDir)

    val listedMeta = listDatasets(storeDir).single()
    val versionDir = storeDir.resolve(listedMeta.id.name).resolve(listedMeta.id.version)
    val (_, recordCount) = runBlocking { readDatasetInfo(versionDir) }

    assertEquals(0L, recordCount)
  }

  @Test
  fun `multiple records written across open-write sessions are all counted`() {
    val storeDir = tempDir.resolve("multi-session-store")

    val spec = DatasetYamlSpec(name = "incremental", schema = mapOf("n" to "Int"))
    createFromSpec(writeSpecFile(spec), storeDir)

    val listedMeta = listDatasets(storeDir).single()
    val ctx = ChronicleQueueDatasetStorageContext(datastoreDir = storeDir)

    ChronicleQueueDatasetStorage(ctx).use { storage ->
      storage.openToWrite(listedMeta).use { writer ->
        runBlocking { repeat(3) { i -> writer.write(DatasetRecord(mapOf("n" to i))) } }
      }
    }

    ChronicleQueueDatasetStorage(ctx).use { storage ->
      storage.openToWrite(listedMeta).use { writer ->
        runBlocking { repeat(4) { i -> writer.write(DatasetRecord(mapOf("n" to i + 10))) } }
      }
    }

    val versionDir = storeDir.resolve(listedMeta.id.name).resolve(listedMeta.id.version)
    val (_, recordCount) = runBlocking { readDatasetInfo(versionDir) }

    assertEquals(7L, recordCount)
  }
}
