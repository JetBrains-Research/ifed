package org.jetbrains.ifed.dataset.chronicleQueue

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import net.openhft.chronicle.queue.ChronicleQueue
import net.openhft.chronicle.queue.ExcerptAppender
import net.openhft.chronicle.queue.ExcerptTailer
import net.openhft.chronicle.queue.RollCycle
import net.openhft.chronicle.queue.RollCycles
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueueBuilder
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.jetbrains.ifed.dataset.api.*
import org.jetbrains.ifed.dataset.common.RateLimitedDatasetWriter
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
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

internal data class QueueKey(val path: Path, val readOnly: Boolean)

internal class QueueEntry(val queue: ChronicleQueue) {
  var refs = 0
}

internal class QueueHandle(
  private val key: QueueKey,
  private val entry: QueueEntry,
  private val storage: ChronicleQueueDatasetStorage,
) {
  private val released = AtomicBoolean(false)

  val queue: ChronicleQueue get() = entry.queue
  val path: Path get() = key.path

  // onLastRelease runs when no handle on this dataset path is live any more, in either mode
  fun release(onLastRelease: (() -> Unit)? = null) {
    if (released.compareAndSet(false, true)) storage.releaseQueue(key, entry, onLastRelease)
  }
}

// a dataset with nothing readable holds no queue, so the reader needs no state
private object EmptyDatasetReader : DatasetReader {
  override suspend fun count(): Long = 0L
  override suspend fun iterate(): Sequence<DatasetRecord> = emptySequence()
  override fun close() {}
}

class ChronicleQueueDatasetStorage(private val ctx: ChronicleQueueDatasetStorageContext) : DatasetStorage {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(ChronicleQueueDatasetStorage::class.java)
  }

  @Volatile
  private var dirty = false

  private val queuesLock = ReentrantLock()
  private val queues = HashMap<QueueKey, QueueEntry>()

  // a fixed stripe count keeps the lock set bounded against server-supplied dataset versions
  private val pathLocks = Array(64) { ReentrantLock() }

  // the purge belongs to the path, not to whichever handle happens to release last
  private val pendingPurges = ConcurrentHashMap<Path, () -> Unit>()

  // lock order is always pathLock then queuesLock, never the reverse
  private fun pathLock(path: Path): ReentrantLock = pathLocks[Math.floorMod(path.hashCode(), pathLocks.size)]

  override fun openToRead(id: DatasetIdentity): DatasetReader {
    val path = ctx.datastoreDir.resolve(id.name).resolve(id.version)
    // the listing and the acquire belong to the path lock; queuesLock is only ever taken inside it
    val handle = pathLock(path).withLock {
      if (!path.exists() || path.listDirectoryEntries("*.cq4").isEmpty()) {
        log.debug("Dataset '{}' version '{}' has nothing to read at {}", id.name, id.version, path)
        return EmptyDatasetReader
      }
      acquireForRead(path)
    }
    return try {
      ChronicleQueueDatasetReader(handle)
    } catch (e: Throwable) {
      handle.release()
      throw e
    }
  }

  override fun openToWrite(metadata: DatasetMetadata): DatasetWriter {
    val id = metadata.id
    val path = ctx.datastoreDir.resolve(id.name).resolve(id.version)
    val retention = metadata.retention
    val blockSize = calculateBlockSize(retention)
    val rollCycle = selectRollCycle(retention, blockSize)
    // the path lock is shared with the purge, so a concurrent last release cannot unlink what we just wrote
    val handle = pathLock(path).withLock {
      path.createDirectories()
      metadata.save(path.resolve(META_FILE))
      acquireForWrite(path, rollCycle, blockSize)
    }
    dirty = true
    return try {
      val writer = ChronicleQueueDatasetWriter(handle, retention, ctx.retentionFrequency)
      RateLimitedDatasetWriter.wrap(writer, retention)
    } catch (e: Throwable) {
      handle.release()
      throw e
    }
  }

  // the caller's path lock keeps the mode decision and the acquire one atom for this path
  private fun acquireForRead(path: Path): QueueHandle {
    val readWrite = QueueKey(path, readOnly = false)
    // rival queues on one directory fight over the same mappings, so share a live read-write queue
    val key = if (queuesLock.withLock { queues.containsKey(readWrite) }) readWrite else QueueKey(path, readOnly = true)
    return acquire(key) {
      SingleChronicleQueueBuilder.binary(path)
        .readOnly(true)
        .build()
    }
  }

  private fun acquireForWrite(path: Path, rollCycle: RollCycle, blockSize: Long): QueueHandle =
    acquire(QueueKey(path, readOnly = false)) {
      log.debug("Creating queue '{}' with roll cycle '{}', block size '{}'", path, rollCycle, blockSize)
      SingleChronicleQueueBuilder.binary(path)
        .rollCycle(rollCycle)
        .blockSize(blockSize.toInt())
        .build()
    }

  private fun acquire(key: QueueKey, build: () -> ChronicleQueue): QueueHandle {
    reuse(key)?.let { return it }
    // mmap and file I/O must stay out of queuesLock; same-path opens are already serialised by the path lock
    val built = build()
    var rival: ChronicleQueue? = null
    val handle = queuesLock.withLock {
      val existing = queues[key]
      val entry = if (existing != null) {
        rival = built
        existing
      } else {
        QueueEntry(built).also { queues[key] = it }
      }
      entry.refs++
      QueueHandle(key, entry, this)
    }
    rival?.let { closeQueue(key.path, it) }
    return handle
  }

  private fun reuse(key: QueueKey): QueueHandle? = queuesLock.withLock {
    queues[key]?.let { entry ->
      entry.refs++
      QueueHandle(key, entry, this)
    }
  }

  private fun closeQueue(path: Path, queue: ChronicleQueue) {
    try {
      queue.close()
    } catch (e: Exception) {
      log.warn("Failed to close queue '{}'", path, e)
    }
  }

  internal fun releaseQueue(key: QueueKey, entry: QueueEntry, onLastRelease: (() -> Unit)?) {
    pathLock(key.path).withLock {
      if (onLastRelease != null) pendingPurges[key.path] = onLastRelease
      var toClose: ChronicleQueue? = null
      val last = queuesLock.withLock {
        // a stale handle must not decrement a fresh entry for the same key
        if (queues[key] === entry && --entry.refs <= 0) {
          queues.remove(key)
          toClose = entry.queue
        }
        // a concurrent acquire for this path must take the same path lock, so this answer stays valid
        queues.keys.none { it.path == key.path }
      }
      toClose?.let { closeQueue(key.path, it) }
      if (last) pendingPurges.remove(key.path)?.invoke()
      else log.debug("Queue '{}' is still open elsewhere, skipping purge", key.path)
    }
  }

  // test seam for the one-queue-instance-per-path invariant
  internal fun openQueueCount(): Int = queuesLock.withLock { queues.size }

  override fun list(): List<DatasetMetadata> {
    if (!ctx.datastoreDir.exists()) return emptyList()
    val result = mutableListOf<DatasetMetadata>()
    for (datasetDir in ctx.datastoreDir.listDirectoryEntries().filter { it.isDirectory(LinkOption.NOFOLLOW_LINKS) }) {
      // a concurrent purge can unlink a dataset or version directory mid-scan
      val versionDirs = try {
        datasetDir.listDirectoryEntries().filter { it.isDirectory(LinkOption.NOFOLLOW_LINKS) }
      } catch (e: NoSuchFileException) {
        log.debug("Skipping vanished dataset at {}: {}", datasetDir, e.message)
        continue
      } catch (e: IOException) {
        log.warn("Skipping dataset at {}: {}", datasetDir, e.message)
        continue
      }
      for (versionDir in versionDirs) {
        val metaPath = versionDir.resolve(META_FILE)
        if (metaPath.exists()) {
          try {
            result.add(DatasetMetadata.load(metaPath))
          } catch (e: NoSuchFileException) {
            log.debug("Skipping vanished dataset at {}: {}", versionDir, e.message)
          } catch (e: IOException) {
            log.warn("Skipping dataset at {}: {}", versionDir, e.message)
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
    // bookkeeping under the lock, msync and munmap after it
    val remaining = queuesLock.withLock {
      queues.map { (key, entry) -> key to entry.queue }.also { queues.clear() }
    }
    if (remaining.isNotEmpty()) {
      log.warn("Closing storage with {} dataset queue(s) still open", remaining.size)
      for ((key, queue) in remaining) {
        try {
          queue.close()
        } catch (e: Exception) {
          log.warn("Failed to close queue '{}'", key.path, e)
        }
      }
    }
    if (!ctx.datastoreDir.exists()) return
    if (!dirty) return
    for (datasetDir in ctx.datastoreDir.listDirectoryEntries().filter { it.isDirectory(LinkOption.NOFOLLOW_LINKS) }) {
      // a queue opened concurrently under this dataset still has its files mapped
      if (queuesLock.withLock { queues.keys.any { it.path.startsWith(datasetDir) } }) continue
      try {
        val hasVersions = datasetDir.listDirectoryEntries().any { it.isDirectory(LinkOption.NOFOLLOW_LINKS) }
        if (!hasVersions) {
          log.debug("Removing empty dataset '{}'", datasetDir)
          deleteRecursivelyNoFollow(datasetDir)
        }
      } catch (e: IOException) {
        log.debug("Skipping dataset at {}: {}", datasetDir, e.message)
      }
    }
  }
}

class ChronicleQueueDatasetReader internal constructor(
  private val handle: QueueHandle,
) : DatasetReader {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(ChronicleQueueDatasetReader::class.java)
  }

  // volatile for the reads outside the monitor
  @Volatile
  private var closed = false
  private val tailersMonitor = Any()
  private val tailers = mutableListOf<ExcerptTailer>()

  // count() reuses its thread's tailer: a cached tailer costs microseconds against milliseconds for a fresh one
  private val cachedTailer = ThreadLocal.withInitial { newTailer() }

  // the monitor makes "created but not registered" unrepresentable against a concurrent close()
  private fun newTailer(): ExcerptTailer = synchronized(tailersMonitor) {
    check(!closed) { "Dataset reader for '${handle.path}' is closed" }
    handle.queue.createTailer().also { tailers.add(it) }
  }

  private fun dropTailer(t: ExcerptTailer) {
    synchronized(tailersMonitor) { tailers.remove(t) }
    try {
      t.close()
    } catch (e: Exception) {
      log.warn("Failed to close tailer for queue '{}'", handle.path, e)
    }
  }

  override suspend fun count(): Long {
    // ThreadLocal.get() skips the initializer after the first call, so nothing else covers this
    check(!closed) { "Dataset reader for '${handle.path}' is closed" }
    val t = cachedTailer.get()
    t.toStart()
    var count = 0L
    while (t.readDocument { _ -> }) {
      count++
    }
    return count
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun iterate() = sequence {
    // the builder body runs once per pass, so each pass owns its tailer and releases it when it ends
    val t = newTailer()
    try {
      t.toStart()
      var bytes: ByteArray? = null
      while (t.readDocument { bytes = it.bytes().toByteArray() }) {
        val b = bytes ?: continue
        val serializable = ProtoBuf.decodeFromByteArray(SerializableDatasetRecord.serializer(), b)
        yield(serializable.toDatasetRecord())
      }
    } finally {
      dropTailer(t)
    }
  }

  override fun close() {
    val drained = synchronized(tailersMonitor) {
      if (closed) return
      closed = true
      tailers.toList().also { tailers.clear() }
    }
    try {
      drained.forEach { t ->
        try {
          t.close()
        } catch (e: Exception) {
          log.warn("Failed to close tailer for queue '{}'", handle.path, e)
        }
      }
    } finally {
      handle.release()
    }
  }
}

class ChronicleQueueDatasetWriter internal constructor(
  private val handle: QueueHandle,
  private val retentionPolicy: RetentionPolicy,
  private val retentionFrequency: Long
) : DatasetWriter {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(ChronicleQueueDatasetWriter::class.java)
  }

  // captured up front: the final shrink runs after the shared queue is closed
  private val rollCycleLengthInMillis = handle.queue.rollCycle().lengthInMillis()

  // volatile for the reads outside the monitor
  @Volatile
  private var closed = false
  private val appendersMonitor = Any()
  private val appenders = mutableListOf<ExcerptAppender>()
  private val appender = ThreadLocal.withInitial { newAppender() }
  private val recordCount = AtomicLong()
  private val shrinkLock = ReentrantLock()

  // the monitor makes "created but not registered" unrepresentable against a concurrent close()
  private fun newAppender(): ExcerptAppender = synchronized(appendersMonitor) {
    check(!closed) { "Dataset writer for '${handle.path}' is closed" }
    handle.queue.createAppender().also { appenders.add(it) }
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun write(record: DatasetRecord) {
    check(!closed) { "Dataset writer for '${handle.path}' is closed" }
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
    if (!handle.path.exists()) return
    val queueFiles = handle.path.listDirectoryEntries("*.cq4").sortedBy { it.fileName.toString() }
    if (queueFiles.isEmpty()) return
    val last = queueFiles.last()
    val fileAttrs = queueFiles.mapNotNull { file ->
      // a rival shrink or purge can unlink a listed file before it is stat'ed
      try {
        file to Files.readAttributes(file, BasicFileAttributes::class.java)
      } catch (e: NoSuchFileException) {
        log.debug("Skipping vanished queue file {}: {}", file, e.message)
        null
      } catch (e: IOException) {
        log.warn("Skipping unreadable queue file {}: {}", file, e.message)
        null
      }
    }
    val filesToDelete = mutableSetOf<Path>()
    if (maxSize != null) {
      // a positive cap keeps the newest file, so retention never empties the dataset
      val keepNewest = guardLast || maxSize > 0
      var totalSize = fileAttrs.sumOf { it.second.size() }
      for ((file, attrs) in fileAttrs) {
        if (totalSize <= maxSize) break
        if (keepNewest && file == last) break
        totalSize -= attrs.size()
        filesToDelete.add(file)
      }
    }
    if (maxAge != null) {
      // a positive bound keeps the newest file, so retention never empties the dataset
      val keepNewest = guardLast || maxAge.isPositive()
      val cutoffTime = System.currentTimeMillis() - maxAge.inWholeMilliseconds
      for ((file, attrs) in fileAttrs) {
        if (keepNewest && file == last) continue
        val creationTime =
          attrs.creationTime().toMillis().let { if (it == 0L) attrs.lastModifiedTime().toMillis() else it }
        val cycleEndTime = creationTime + rollCycleLengthInMillis
        if (cycleEndTime < cutoffTime) {
          filesToDelete.add(file)
        }
      }
    }
    log.debug("Deleting {} files from queue '{}'", filesToDelete.size, handle.path)
    filesToDelete.forEach { file ->
      try {
        file.deleteIfExists()
      } catch (e: Exception) {
        log.warn("Failed to delete queue file {}", file, e)
      }
    }
  }

  override fun close() {
    val drained = synchronized(appendersMonitor) {
      if (closed) return
      closed = true
      appenders.toList().also { appenders.clear() }
    }
    try {
      drained.forEach { a ->
        try {
          a.close()
        } catch (e: Exception) {
          log.warn("Failed to close appender for queue '{}'", handle.path, e)
        }
      }
    } finally {
      handle.release {
        shrink(false)
        if (handle.path.exists() && handle.path.listDirectoryEntries("*.cq4").isEmpty()) {
          log.debug("Removing empty dataset version '{}'", handle.path)
          deleteRecursivelyNoFollow(handle.path)
        }
      }
    }
  }
}
