package org.jetbrains.ifed.dataset.api

import kotlinx.serialization.Serializable

// DatasetRecord should be transformed into kotlin reflection and for tf.example
@Serializable
data class DatasetRecord(
  val fields: Map<String, Any>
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
}

class DatasetReaderNoOp : DatasetReader {
  override suspend fun count(): Long = 0L
  override suspend fun iterate() = emptySequence<DatasetRecord>()
}

class DatasetStorageNoOp : DatasetStorage {
  override fun openToRead(datasetUri: String) = DatasetReaderNoOp()
}
