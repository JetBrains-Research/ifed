package org.jetbrains.ifed.dataset.chronicleQueue

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import net.openhft.chronicle.queue.ChronicleQueue
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueueBuilder
import org.jetbrains.ifed.dataset.api.*
import java.nio.file.Path
import kotlin.io.path.*

class ChronicleQueueDatasetStorage(private val appDir: Path) : DatasetStorage {
  override fun openToRead(datasetUri: String): DatasetReader {
    val path = appDir.resolve(datasetUri)
    val queue = SingleChronicleQueueBuilder.binary(path).build()
    return ChronicleQueueDatasetReader(queue)
  }

  override fun openToWrite(datasetUri: String, retentionPolicy: RetentionPolicy): DatasetWriter {
    val path = appDir.resolve(datasetUri)
    val queue = SingleChronicleQueueBuilder.binary(path).build()
    return ChronicleQueueDatasetWriter(queue, path, retentionPolicy)
  }
}

class ChronicleQueueDatasetReader(private val queue: ChronicleQueue) : DatasetReader {
  private val tailer = ThreadLocal.withInitial { queue.createTailer() }

  override suspend fun count(): Long {
    val firstIndex = queue.firstIndex()
    val lastIndex = queue.lastIndex()
    // If the queue is empty, the firstIndex and lastIndex will be special sentinel values
    // firstIndex will be Long.MIN_VALUE + 1 when empty
    // lastIndex will be Long.MIN_VALUE when empty
    return if (firstIndex > lastIndex) 0 else lastIndex - firstIndex + 1
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun iterate() = sequence {
    var bytes: ByteArray? = null
    while (tailer.get().readDocument { bytes = it.bytes().toByteArray() }) {
      val serializable = ProtoBuf.decodeFromByteArray(SerializableDatasetRecord.serializer(), bytes!!)
      yield(serializable.toDatasetRecord())
    }
  }
}

class ChronicleQueueDatasetWriter(
  private val queue: ChronicleQueue,
  private val queuePath: Path,
  private val retentionPolicy: RetentionPolicy
) : DatasetWriter {
  private val appender = ThreadLocal.withInitial { queue.createAppender() }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun write(record: DatasetRecord) {
    val serializable = record.toSerializable()
    val proto = ProtoBuf.encodeToByteArray(SerializableDatasetRecord.serializer(), serializable)
    appender.get().writeBytes { bytes -> bytes.write(proto) }

    applyRetention()
  }

  private fun applyRetention() {
    val maxSize = retentionPolicy.maxSize
    val maxAge = retentionPolicy.maxAge

    if (maxSize == null && maxAge == null) return

    if (!queuePath.exists()) return

    val queueFiles = queuePath.listDirectoryEntries("*.cq4")
      .sortedBy { it.fileName.toString() }

    if (queueFiles.isEmpty()) return

    val filesToDelete = mutableSetOf<Path>()

    // Apply size-based retention
    if (maxSize != null) {
      var totalSize = queueFiles.sumOf { it.fileSize() }
      var deleteIndex = 0

      while (totalSize > maxSize && deleteIndex < queueFiles.size - 1) {
        val fileToDelete = queueFiles[deleteIndex]
        totalSize -= fileToDelete.fileSize()
        filesToDelete.add(fileToDelete)
        deleteIndex++
      }
    }

    // Apply time-based retention
    if (maxAge != null) {
      val now = System.currentTimeMillis()
      val cutoffTime = now - maxAge.inWholeMilliseconds

      for (file in queueFiles) {
        val fileModifiedTime = file.getLastModifiedTime().toMillis()
        // Don't delete the most recent file
        if (fileModifiedTime < cutoffTime && file != queueFiles.last()) {
          filesToDelete.add(file)
        }
      }
    }

    // Delete the files
    filesToDelete.forEach { file ->
      try {
        file.deleteIfExists()
      } catch (e: Exception) {
        // Log but don't fail on deletion errors
        System.err.println("Failed to delete queue file $file: ${e.message}")
      }
    }
  }
}
