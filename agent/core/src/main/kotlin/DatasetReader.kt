package org.jetbrains.ifed.agent.core

interface DatasetReader {
  suspend fun count(): Long
}

interface DatasetStorage {
  fun openRead(datasetUri: String): DatasetReader
}

class DatasetReaderNoOp : DatasetReader {
  override suspend fun count(): Long = 0L
}

class DatasetStorageNoOp : DatasetStorage {
  override fun openRead(datasetUri: String) = DatasetReaderNoOp()
}

