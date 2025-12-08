package org.jetbrains.ifed.dataset.api

class DatasetStorageNoOp : DatasetStorage {
  override fun openToRead(datasetUri: String) = object : DatasetReader {
    override suspend fun count(): Long = 0L
    override suspend fun iterate() = emptySequence<DatasetRecord>()
  }

  override fun openToWrite(datasetUri: String) = object : DatasetWriter {
    override suspend fun write(record: DatasetRecord) {}
  }
}
