package org.jetbrains.ifed.dataset.api

import java.time.Duration

data class DatasetRecord(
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

interface DatasetStorage {
  fun openToRead(dataset: String): DatasetReader
  fun openToWrite(dataset: String, retention: RetentionPolicy): DatasetWriter
}
