package org.jetbrains.ifed.tool

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.dataset.chronicleQueue.save
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals

class DataReadTest {

  @TempDir
  lateinit var tempDir: Path

  private lateinit var capturedOut: ByteArrayOutputStream
  private lateinit var originalOut: PrintStream

  @BeforeEach
  fun redirectStdout() {
    originalOut = System.out
    capturedOut = ByteArrayOutputStream()
    System.setOut(PrintStream(capturedOut, true))
  }

  @AfterEach
  fun restoreStdout() {
    System.setOut(originalOut)
  }

  private fun captured(): String = capturedOut.toString(Charsets.UTF_8)

  private val fields = mapOf("name" to "kotlin.String", "score" to "kotlin.Int")
  private val metadata = DatasetMetadata(
    id = DatasetIdentity.of(name = "TestData", fields = fields),
    retention = RetentionPolicy(),
    fields = fields,
  )

  private fun writeRecords(vararg records: Map<String, Any?>) {
    val ctx = ChronicleQueueDatasetStorageContext(datastoreDir = tempDir)
    ChronicleQueueDatasetStorage(ctx).use { storage ->
      storage.openToWrite(metadata).use { writer ->
        kotlinx.coroutines.runBlocking {
          records.forEach { writer.write(DatasetRecord(it)) }
        }
      }
    }
  }

  private fun versionDir(): Path = tempDir.resolve(metadata.id.name).resolve(metadata.id.version)

  @Test
  fun `prints records in vertical layout`() = runTest {
    writeRecords(
      mapOf("name" to "Alice", "score" to 90),
      mapOf("name" to "Bob", "score" to 75),
    )

    readDataset(versionDir(), limit = 100)

    val output = captured()
    val recordOutput = output.substring(output.indexOf("Record 1:"))
    assertEquals(
      """
        |Record 1:
        |  name   Alice
        |  score  90
        |
        |Record 2:
        |  name   Bob
        |  score  75
        |
        |2 record(s)
        |
      """.trimMargin(),
      recordOutput,
    )
  }

  @Test
  fun `aligns field names by longest name`() = runTest {
    writeRecords(mapOf("name" to "Alice", "score" to 90))

    readDataset(versionDir(), limit = 100)
    val lines = captured().lines()

    val nameLine = lines.first { it.trimStart().startsWith("name") }
    val scoreLine = lines.first { it.trimStart().startsWith("score") }
    val nameValueIdx = nameLine.indexOf("Alice")
    val scoreValueIdx = scoreLine.indexOf("90")
    assertEquals(nameValueIdx, scoreValueIdx)
  }

  @Test
  fun `respects limit`() = runTest {
    writeRecords(
      mapOf("name" to "Alice", "score" to 1),
      mapOf("name" to "Bob", "score" to 2),
      mapOf("name" to "Charlie", "score" to 3),
    )

    readDataset(versionDir(), limit = 2)
    val output = captured()

    assertContains(output, "Record 1:")
    assertContains(output, "Record 2:")
    assertContains(output, "2 record(s)")
    assertEquals(-1, output.indexOf("Charlie"))
  }

  @Test
  fun `prints message for empty dataset`() = runTest {
    val dir = versionDir()
    dir.toFile().mkdirs()
    metadata.save(dir.resolve(".meta"))

    readDataset(dir, limit = 100)

    assertContains(captured(), "No records found")
  }

  @Test
  fun `handles null field values`() = runTest {
    writeRecords(mapOf("name" to "Alice", "score" to null))

    readDataset(versionDir(), limit = 100)

    assertContains(captured(), "null")
  }
}
