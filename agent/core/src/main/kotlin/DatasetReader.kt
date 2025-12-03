package org.jetbrains.ifed.agent.core

class DatasetReader {
  suspend fun count(): Long = 0L
}

class DatasetReaderFactory {
  fun open(datasetUri: String) = DatasetReader()
}

