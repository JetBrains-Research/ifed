package org.jetbrains.ifed.dataset.chronicleQueue

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import net.openhft.chronicle.queue.ChronicleQueue
import net.openhft.chronicle.queue.RollCycle
import net.openhft.chronicle.queue.RollCycles
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueueBuilder
import org.jetbrains.ifed.dataset.api.*
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.*
import kotlin.math.max

data class ChronicleQueueDatasetStorageContext(
  val appDir: Path,
  val retentionFrequency: Long = 1000L,
)

private const val KB = 1024L
private const val MB = 1024L * 1024
private const val GB = 1024L * 1024 * 1024
private const val META_FILE = ".meta"

class ChronicleQueueDatasetStorage(private val ctx: ChronicleQueueDatasetStorageContext) : DatasetStorage {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(ChronicleQueueDatasetStorage::class.java)
  }

  private val writerCache = ConcurrentHashMap<String, DatasetWriter>()

  override fun openToRead(dataset: String, version: String): DatasetReader {
    val path = ctx.appDir.resolve(dataset).resolve(version)
    if (!path.exists()) {
      log.debug("Dataset '{}' version '{}' not found at {}", dataset, version, path)
    }

    val queue = SingleChronicleQueueBuilder.binary(path)
      .readOnly(true)
      .build()
    return ChronicleQueueDatasetReader(queue)
  }

  override fun openToWrite(metadata: DatasetMetadata, retention: RetentionPolicy): DatasetWriter {
    val version = metadata.version()
    val cacheKey = "${metadata.name}/$version"
    writerCache[cacheKey]?.let { return it }

    val path = ctx.appDir.resolve(metadata.name).resolve(version)
    path.createDirectories()

    val metaPath = path.resolve(META_FILE)
    validateOrStoreMeta(metaPath, metadata)

    val blockSize = calculateBlockSize(retention)
    val rollCycle = selectRollCycle(retention, blockSize)
    log.debug("Creating queue '{}' with roll cycle '{}', block size '{}'", path, rollCycle, blockSize)
    val queue = SingleChronicleQueueBuilder.binary(path)
      .rollCycle(rollCycle)
      .blockSize(blockSize.toInt())
      .build()
    val writer = ChronicleQueueDatasetWriter(queue, path, retention, ctx.retentionFrequency)
    writerCache[cacheKey] = writer
    return writer
  }

  override fun openAllForWrite(retention: RetentionPolicy): Map<String, DatasetWriter> {
    if (!ctx.appDir.exists()) return emptyMap()
    val result = mutableMapOf<String, DatasetWriter>()
    for (datasetDir in ctx.appDir.listDirectoryEntries().filter { it.isDirectory() }) {
      for (versionDir in datasetDir.listDirectoryEntries().filter { it.isDirectory() }) {
        val metaPath = versionDir.resolve(META_FILE)
        if (metaPath.exists()) {
          val metadata = readMeta(metaPath)
          val writer = openToWrite(metadata, retention)
          result["${datasetDir.name}/${versionDir.name}"] = writer
        }
      }
    }
    return result
  }

  private fun validateOrStoreMeta(metaPath: Path, metadata: DatasetMetadata) {
    if (metaPath.exists()) {
      val existing = readMeta(metaPath)
      val existingVersion = existing.version()
      val newVersion = metadata.version()
      check(existingVersion == newVersion) {
        "Schema hash mismatch for dataset '${metadata.name}': existing=$existingVersion, new=$newVersion"
      }
    } else {
      metaPath.writeText(Json.encodeToString(DatasetMetadata.serializer(), metadata))
    }
  }

  private fun readMeta(metaPath: Path): DatasetMetadata {
    return Json.decodeFromString(DatasetMetadata.serializer(), metaPath.readText())
  }

  private fun calculateBlockSize(policy: RetentionPolicy): Long {
    policy.maxSizeBytes?.let { maxSize ->
      val targetBlockSize = maxSize / 10
      return targetBlockSize.coerceIn(64 * KB, 2 * GB)
    }

    return 64 * MB
  }

  private fun selectRollCycle(policy: RetentionPolicy, blockSize: Long): RollCycle {
    policy.maxSizeBytes?.let { maxSize ->
      val targetCycleSize = max(maxSize / 10, blockSize)
      return when {
        targetCycleSize <= 128 * KB -> ExtendedRollCycles.SECONDLY
        targetCycleSize <= 1 * MB -> RollCycles.FIVE_MINUTELY
        targetCycleSize <= 16 * MB -> RollCycles.TEN_MINUTELY
        targetCycleSize <= 64 * MB -> RollCycles.HALF_HOURLY
        targetCycleSize <= 128 * MB -> RollCycles.FAST_HOURLY
        else -> RollCycles.FAST_DAILY
      }
    }

    policy.maxAge?.let { maxAge ->
      return when {
        maxAge.toSeconds() < 60 -> ExtendedRollCycles.SECONDLY
        maxAge.toHours() < 24 -> RollCycles.FAST_HOURLY
        else -> RollCycles.FAST_DAILY
      }
    }

    return RollCycles.FAST_DAILY
  }

  override fun close() {
    writerCache.forEach { (_, writer) -> writer.close() }
  }
}

class ChronicleQueueDatasetReader(private val queue: ChronicleQueue) : DatasetReader {
  private val tailer = ThreadLocal.withInitial { queue.createTailer() }

  override suspend fun count(): Long {
    tailer.get().toStart()
    var count = 0L
    while (tailer.get().readDocument { _ -> }) {
      count++
    }
    return count
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun iterate() = sequence {
    tailer.get().toStart()
    var bytes: ByteArray? = null
    while (tailer.get().readDocument { bytes = it.bytes().toByteArray() }) {
      val serializable = ProtoBuf.decodeFromByteArray(SerializableDatasetRecord.serializer(), bytes!!)
      yield(serializable.toDatasetRecord())
    }
  }

  override fun close() {
    queue.close()
  }
}

class ChronicleQueueDatasetWriter(
  private val queue: ChronicleQueue,
  private val queuePath: Path,
  private val retentionPolicy: RetentionPolicy,
  private val retentionFrequency: Long
) : DatasetWriter {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(ChronicleQueueDatasetWriter::class.java)
  }

  private val appender = ThreadLocal.withInitial { queue.createAppender() }
  private var recordCount = 0L

  // todo: optimize write path
  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun write(record: DatasetRecord) {
    val serializable = record.toSerializable()
    val proto = ProtoBuf.encodeToByteArray(SerializableDatasetRecord.serializer(), serializable)
    appender.get().writeBytes { bytes -> bytes.write(proto) }

    if (++recordCount % retentionFrequency == 0L) {
      shrink()
    }
  }

  private fun shrink() {
    log.debug("Shrinking queue '{}' by policy '{}'", queuePath, retentionPolicy)
    val maxSize = retentionPolicy.maxSizeBytes
    val maxAge = retentionPolicy.maxAge
    if (maxSize == null && maxAge == null) return
    if (!queuePath.exists()) return
    val queueFiles = queuePath.listDirectoryEntries("*.cq4").sortedBy { it.fileName.toString() }
    if (queueFiles.isEmpty()) return
    val filesToDelete = mutableSetOf<Path>()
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

    if (maxAge != null) {
      val now = System.currentTimeMillis()
      val cutoffTime = now - maxAge.toMillis()
      for (file in queueFiles) {
        val fileModifiedTime = file.getLastModifiedTime().toMillis()
        if (fileModifiedTime < cutoffTime && file != queueFiles.last()) {
          filesToDelete.add(file)
        }
      }
    }

    log.debug("Deleting {} files from queue '{}'", filesToDelete.size, queuePath)
    filesToDelete.forEach { file ->
      try {
        file.deleteIfExists()
      } catch (e: Exception) {
        log.warn("Failed to delete queue file $file", e)
      }
    }
  }

  override fun close() {
    queue.close()
  }
}
