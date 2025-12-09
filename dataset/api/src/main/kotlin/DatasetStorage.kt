package org.jetbrains.ifed.dataset.api

import org.jetbrains.ifed.common.std.NoArg
import java.time.Duration

@NoArg
data class DatasetReference(
  val appName: String,
  val datasetName: String,
)

data class DatasetRecord(
  val fields: Map<String, Any?>
)

data class RetentionPolicy(
  val maxSizeBytes: Long? = null, // Maximum size in bytes
  val maxAge: Duration? = null // Maximum age of records
)

interface DatasetReader {
  suspend fun count(): Long
  suspend fun iterate(): Sequence<DatasetRecord>
}

interface DatasetWriter {
  suspend fun write(record: DatasetRecord)
}

interface DatasetStorage {
  fun openToRead(dataset: DatasetReference): DatasetReader
  fun openToWrite(dataset: DatasetReference, retention: RetentionPolicy): DatasetWriter
}
