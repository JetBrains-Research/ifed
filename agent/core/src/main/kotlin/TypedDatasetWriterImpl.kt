package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.agent.api.TypedDatasetWriter
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetWriter

class TypedDatasetWriterImpl<T : Any>(
  private val delegate: DatasetWriter,
  override val version: String,
  private val fieldExtractors: List<Pair<String, (T) -> Any?>>,
) : TypedDatasetWriter<T> {
  private val names = Array(fieldExtractors.size) { fieldExtractors[it].first }
  private val getters = Array(fieldExtractors.size) { fieldExtractors[it].second }
  private val values = arrayOfNulls<Any?>(names.size)
  private val mapView = ArrayBackedMap(names, values)

  override suspend fun write(record: T) {
    for (i in getters.indices) {
      values[i] = getters[i](record)
    }

    try {
      delegate.write(DatasetRecord(mapView))
    } finally {
      // clear references to allow GC of record values
      values.fill(null)
    }
  }
}
