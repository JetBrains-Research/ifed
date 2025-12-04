package org.jetbrains.ifed.dataset.api

import kotlinx.io.bytestring.ByteString


interface DatasetReader {
  suspend fun count(): Long
  suspend fun iterate(): Sequence<ByteString>
}

interface DatasetStorage {
  fun openToRead(datasetUri: String): DatasetReader
}

class DatasetReaderNoOp : DatasetReader {
  override suspend fun count(): Long = 0L
  override suspend fun iterate() = emptySequence<ByteString>()
}

class DatasetStorageNoOp : DatasetStorage {
  override fun openToRead(datasetUri: String) = DatasetReaderNoOp()
}
