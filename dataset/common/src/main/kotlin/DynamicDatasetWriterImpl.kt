package org.jetbrains.ifed.dataset.common

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.ifed.dataset.api.*
import org.slf4j.LoggerFactory

class DynamicDatasetWriterImpl(
  private val name: String,
  private val datasets: DatasetStorage,
  private val retention: RetentionPolicy,
  // runs under the writer's mutex, which is not reentrant: must not block or re-enter the writer
  private val onShapeOpened: () -> Unit = {},
) : DynamicDatasetWriter {
  companion object {
    private val log = LoggerFactory.getLogger(DynamicDatasetWriterImpl::class.java)

    // one agent reports at most 64 descriptors across every dataset it owns, so stay well under that
    private const val MAX_SHAPES = 32
  }

  private class Shape(
    val keys: Array<String>,
    val types: Array<String>,
    val delegate: DatasetWriter,
  ) {
    fun fastRecord(fields: Map<String, Any?>) = normalizeKnownShape(keys, types, fields)

    fun matches(record: Map<String, Any>) = matchesShape(keys, types, record)
  }

  private val mutex = Mutex()
  private val omissions = OmissionLog(name, log)

  // keyed by version (that hash is the field set), never cleared so a post-close write cannot reopen a queue
  private val shapes = HashMap<String, Shape>()
  private var lastShape: Shape? = null

  // volatile for the read under the mutex against a close() from another thread
  @Volatile
  private var closed = false

  init {
    // fail on a bad dataset name here, not on the first write
    DatasetIdentity.of(name, emptyMap<String, String>())
  }

  override suspend fun write(fields: Map<String, Any?>) {
    // the shapes/warned state is shared, so one record at a time
    mutex.withLock {
      check(!closed) { "Dynamic dataset writer for '$name' is closed" }
      val known = lastShape
      if (known != null) {
        // steady producer: no sort, no name validation, no version hash
        val fast = known.fastRecord(fields)
        if (fast != null) {
          store(known, fast)
          return
        }
      }
      val record = normalizeRecord(fields, omissions)
      // nothing storable left: no record, and no version directory for an empty schema
      if (record.isEmpty()) return
      val shape = known?.takeIf { it.matches(record) } ?: resolveShape(record) ?: return
      store(shape, record)
    }
  }

  override fun close() {
    closed = true
    var failure: Exception? = null
    // a snapshot keeps a concurrent insert from aborting the loop; resolveShape closes what it opens after this
    for (shape in shapes.values.toList()) {
      try {
        shape.delegate.close()
      } catch (e: Exception) {
        val first = failure
        if (first == null) failure = e else first.addSuppressed(e)
      }
    }
    failure?.let { throw it }
  }

  private suspend fun store(shape: Shape, record: Map<String, Any>) {
    try {
      shape.delegate.write(DatasetRecord(record))
    } catch (e: Exception) {
      // close() ran under us: report our own contract, not the storage layer's internals
      if (closed) throw IllegalStateException("Dynamic dataset writer for '$name' was closed during a write", e)
      throw e
    }
  }

  private fun resolveShape(record: Map<String, Any>): Shape? {
    val schema = schemaOf(record)
    val id = DatasetIdentity.of(name, schema)
    shapes[id.version]?.let {
      lastShape = it
      return it
    }
    if (shapes.size >= MAX_SHAPES) {
      omissions.warnShapeOverflow(id.version, schema.keys, MAX_SHAPES)
      return null
    }
    val delegate = datasets.openToWrite(DatasetMetadata(id, retention, schema))
    // close() may have snapshotted the shapes before this delegate existed, so it would never be closed
    if (closed) {
      delegate.close()
      throw IllegalStateException("Dynamic dataset writer for '$name' was closed during a write")
    }
    val shape = Shape(schema.keys.toTypedArray(), schema.values.toTypedArray(), delegate)
    shapes[id.version] = shape
    lastShape = shape
    onShapeOpened()
    return shape
  }
}
