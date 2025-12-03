package org.jetbrains.ifed.agent.core

interface DatasetReader {
  suspend fun count(): Long
}

interface DatasetReaderFactory {
  fun open(dataset: String): DatasetReader
}
