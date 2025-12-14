package org.jetbrains.ifed.dataset.api

import org.jetbrains.ifed.common.std.NoArg
import java.time.Duration

@NoArg
data class DatasetReference(
  val app: String, // todo: remove
  val name: String,
)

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
  fun openToRead(dataset: DatasetReference): DatasetReader
  fun openToWrite(dataset: DatasetReference, retention: RetentionPolicy): DatasetWriter
}
