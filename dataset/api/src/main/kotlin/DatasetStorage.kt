package org.jetbrains.ifed.dataset.api

data class DatasetRecord(
  val fields: Map<String, Any?>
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
  fun openToWrite(datasetUri: String): DatasetWriter
}
