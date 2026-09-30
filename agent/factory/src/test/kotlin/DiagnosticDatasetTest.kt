package org.jetbrains.ifed.agent.factory

import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.dataset.common.TypedDatasetWriterImpl
import org.jetbrains.ifed.dataset.common.of
import org.jetbrains.ifed.engine.api.agent.DiagnosticRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DiagnosticDatasetTest {
  @Test
  fun `repeated bootstrap replaces stale diagnostic rows and keeps readable metadata`(@TempDir root: Path) = runBlocking {
    val id = DatasetIdentity.of(DiagnosticRecord::class)
    val other = DatasetIdentity("Diag", "other")
    ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(root)).use { datasets ->
      TypedDatasetWriterImpl(DiagnosticRecord::class, datasets, RetentionPolicy()).use { writer ->
        repeat(2) { writer.write(DiagnosticRecord(x = 99, y = 99.0f)) }
      }
      datasets.openToWrite(DatasetMetadata(other, RetentionPolicy(), mapOf("x" to "kotlin.Int"))).use {
        it.write(DatasetRecord(mapOf("x" to 7)))
      }
      repeat(3) {
        assertEquals(id.version, AgentFactory.writeDiagnosticDataset(root, datasets))
        assertTrue(Files.isRegularFile(root.resolve("Diag").resolve(id.version).resolve(".meta")))
        assertTrue(datasets.list().any { meta -> meta.id == id })
        datasets.openToRead(id).use { reader ->
          assertEquals(1, reader.count())
          assertEquals(mapOf("x" to 1, "y" to 2.0f), reader.iterate().single().fields)
        }
      }
      datasets.openToRead(other).use { reader -> assertEquals(7, reader.iterate().single().fields["x"]) }
    }
    ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(root)).use { reopened ->
      reopened.openToRead(id).use { reader -> assertEquals(1, reader.count()) }
    }
  }
}
