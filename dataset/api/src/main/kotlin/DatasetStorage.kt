package org.jetbrains.ifed.dataset.api

import java.time.Duration

@JvmInline
value class DatasetRecord(
  val fields: Map<String, Any?>
)

data class RetentionPolicy(
  val maxSizeBytes: Long? = null,
  val maxAge: Duration? = null
)

interface DatasetReader : AutoCloseable {
  suspend fun count(): Long
  suspend fun iterate(): Sequence<DatasetRecord>
}

interface DatasetWriter : AutoCloseable {
  suspend fun write(record: DatasetRecord)
}

interface DatasetStorageView {
  fun openToRead(dataset: String, version: String): DatasetReader // todo: use metadata as arg
}

interface DatasetStorage : DatasetStorageView, AutoCloseable {
  fun openToWrite(metadata: DatasetMetadata, retention: RetentionPolicy): DatasetWriter
  fun openAllForWrite(retention: RetentionPolicy): Map<String, DatasetWriter> // todo: remove, add list + openToWrite
}
