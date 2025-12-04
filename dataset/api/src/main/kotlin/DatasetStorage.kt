package org.jetbrains.ifed.dataset.api


interface DatasetReader {
  suspend fun count(): Long
  suspend fun iterate(): Sequence<Any>
}

interface DatasetStorage {
  fun openToRead(datasetUri: String): DatasetReader
}

class DatasetReaderNoOp : DatasetReader {
  override suspend fun count(): Long = 0L
  override suspend fun iterate() = emptySequence<Any>()
}

class DatasetStorageNoOp : DatasetStorage {
  override fun openToRead(datasetUri: String) = DatasetReaderNoOp()
}
