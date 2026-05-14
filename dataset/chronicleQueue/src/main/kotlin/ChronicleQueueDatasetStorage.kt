package org.jetbrains.ifed.dataset.chronicleQueue

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import net.openhft.chronicle.queue.ChronicleQueue
import net.openhft.chronicle.queue.RollCycle
import net.openhft.chronicle.queue.RollCycles
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueueBuilder
import org.jetbrains.ifed.dataset.api.*
import org.jetbrains.ifed.dataset.common.RateLimitedDatasetWriter
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.io.path.*
import kotlin.math.max

data class ChronicleQueueDatasetStorageContext(
  val datastoreDir: Path,
  val retentionFrequency: Long = 1000L,
)

private const val KB = 1024L
private const val MB = 1024L * 1024
private const val META_FILE = ".meta"

fun DatasetMetadata.save(path: Path) = path.writeText(Json.encodeToString(DatasetMetadata.serializer(), this))
fun DatasetMetadata.Companion.load(path: Path) = Json.decodeFromString(DatasetMetadata.serializer(), path.readText())

class ChronicleQueueDatasetStorage(private val ctx: ChronicleQueueDatasetStorageContext) : DatasetStorage {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(ChronicleQueueDatasetStorage::class.java)
  }

  @Volatile
  private var dirty = false

  override fun metadata(id: DatasetIdentity): DatasetMetadata {
    val metaPath = ctx.datastoreDir.resolve(id.name).resolve(id.version).resolve(META_FILE)
    if (!metaPath.exists()) return DatasetMetadata(id = id, retention = RetentionPolicy(), fields = emptyMap())
    return DatasetMetadata.load(metaPath)
  }

  override fun openToRead(id: DatasetIdentity): DatasetReader {
    val path = ctx.datastoreDir.resolve(id.name).resolve(id.version)
    if (!path.exists()) {
      log.debug("Dataset '{}' version '{}' not found at {}", id.name, id.version, path)
    }

    val queue = SingleChronicleQueueBuilder.binary(path)
      .readOnly(true)
      .build()
    return ChronicleQueueDatasetReader(queue)
  }

  override fun openToWrite(metadata: DatasetMetadata): DatasetWriter {
    val id = metadata.id
    val path = ctx.datastoreDir.resolve(id.name).resolve(id.version).also { it.createDirectories() }
    metadata.save(path.resolve(META_FILE))
    val retention = metadata.retention
    val blockSize = calculateBlockSize(retention)
    val rollCycle = selectRollCycle(retention, blockSize)
    log.debug("Creating queue '{}' with roll cycle '{}', block size '{}'", path, rollCycle, blockSize)
    val queue = SingleChronicleQueueBuilder.binary(path)
      .rollCycle(rollCycle)
      .blockSize(blockSize.toInt())
      .build()
    dirty = true
    val writer = ChronicleQueueDatasetWriter(queue, path, retention, ctx.retentionFrequency)
    return RateLimitedDatasetWriter.wrap(writer, retention)
  }

  override fun list(): List<DatasetMetadata> {
    if (!ctx.datastoreDir.exists()) return emptyList()
    val result = mutableListOf<DatasetMetadata>()
    for (datasetDir in ctx.datastoreDir.listDirectoryEntries().filter { it.isDirectory(LinkOption.NOFOLLOW_LINKS) }) {
      for (versionDir in datasetDir.listDirectoryEntries().filter { it.isDirectory(LinkOption.NOFOLLOW_LINKS) }) {
        val metaPath = versionDir.resolve(META_FILE)
        if (metaPath.exists()) {
          try {
            result.add(DatasetMetadata.load(metaPath))
          } catch (e: IllegalArgumentException) {
            log.warn("Skipping dataset at {}: {}", versionDir, e.message)
          }
        }
      }
    }
    return result
  }

  private fun calculateBlockSize(policy: RetentionPolicy): Long {
    policy.maxSizeBytes?.let { maxSize ->
      val targetBlockSize = maxSize / 10
      return targetBlockSize.coerceIn(64 * KB, Int.MAX_VALUE.toLong())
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
        maxAge.inWholeSeconds < 60 -> ExtendedRollCycles.SECONDLY
        maxAge.inWholeHours < 24 -> RollCycles.FAST_HOURLY
        else -> RollCycles.FAST_DAILY
      }
    }

    return RollCycles.FAST_DAILY
  }

  override fun close() {
    if (!ctx.datastoreDir.exists()) return
    if (!dirty) return
    for (datasetDir in ctx.datastoreDir.listDirectoryEntries().filter { it.isDirectory(LinkOption.NOFOLLOW_LINKS) }) {
      val hasVersions = datasetDir.listDirectoryEntries().any { it.isDirectory(LinkOption.NOFOLLOW_LINKS) }
      if (!hasVersions) {
        log.debug("Removing empty dataset '{}'", datasetDir)
        datasetDir.toFile().deleteRecursively()
      }
    }
  }
}

class ChronicleQueueDatasetReader(private val queue: ChronicleQueue) : DatasetReader {
  private val tailer = ThreadLocal.withInitial { queue.createTailer() }

  override suspend fun count(): Long {
    val t = tailer.get()
    t.toStart()
    var count = 0L
    while (t.readDocument { _ -> }) {
      count++
    }
    return count
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun iterate() = sequence {
    val t = tailer.get()
    t.toStart()
    var bytes: ByteArray? = null
    while (t.readDocument { bytes = it.bytes().toByteArray() }) {
      val b = bytes ?: continue
      val serializable = ProtoBuf.decodeFromByteArray(SerializableDatasetRecord.serializer(), b)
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
  private val recordCount = AtomicLong()
  private val shrinkLock = ReentrantLock()

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun write(record: DatasetRecord) {
    val serializable = record.toSerializable()
    val proto = ProtoBuf.encodeToByteArray(SerializableDatasetRecord.serializer(), serializable)
    withContext(Dispatchers.IO) {
      appender.get().writeBytes { bytes -> bytes.write(proto) }
      if (recordCount.incrementAndGet() % retentionFrequency == 0L) {
        if (shrinkLock.tryLock()) {
          try {
            shrink(true)
          } finally {
            shrinkLock.unlock()
          }
        }
      }
    }
  }

  internal fun shrink(guardLast: Boolean) {
    val maxSize = retentionPolicy.maxSizeBytes
    val maxAge = retentionPolicy.maxAge
    if (maxSize == null && maxAge == null) return
    if (!queuePath.exists()) return
    val queueFiles = queuePath.listDirectoryEntries("*.cq4").sortedBy { it.fileName.toString() }
    if (queueFiles.isEmpty()) return
    val last = queueFiles.last()
    val fileAttrs = queueFiles.map { it to Files.readAttributes(it, BasicFileAttributes::class.java) }
    val filesToDelete = mutableSetOf<Path>()
    if (maxSize != null) {
      var totalSize = fileAttrs.sumOf { it.second.size() }
      for ((file, attrs) in fileAttrs) {
        if (totalSize <= maxSize) break
        if (guardLast && file == last) break
        totalSize -= attrs.size()
        filesToDelete.add(file)
      }
    }
    if (maxAge != null) {
      val cutoffTime = System.currentTimeMillis() - maxAge.inWholeMilliseconds
      for ((file, attrs) in fileAttrs) {
        if (guardLast && file == last) continue
        val creationTime =
          attrs.creationTime().toMillis().let { if (it == 0L) attrs.lastModifiedTime().toMillis() else it }
        val cycleEndTime = creationTime + queue.rollCycle().lengthInMillis()
        if (cycleEndTime < cutoffTime) {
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
    shrink(false)
    if (queuePath.exists() && queuePath.listDirectoryEntries("*.cq4").isEmpty()) {
      log.debug("Removing empty dataset version '{}'", queuePath)
      queuePath.toFile().deleteRecursively()
    }
  }
}
