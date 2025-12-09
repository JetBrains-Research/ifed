package org.jetbrains.ifed.dataset.api

import java.time.Duration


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
  fun openToRead(datasetUri: String): DatasetReader
  fun openToWrite(datasetUri: String, retentionPolicy: RetentionPolicy = RetentionPolicy()): DatasetWriter
}
