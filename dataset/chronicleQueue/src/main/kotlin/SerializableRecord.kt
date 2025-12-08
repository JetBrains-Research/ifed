package org.jetbrains.ifed.dataset.chronicleQueue

import kotlinx.serialization.Serializable
import org.jetbrains.ifed.dataset.api.DatasetRecord

@Serializable
sealed class DatasetValue {
  @Serializable
  data class StringValue(val value: String) : DatasetValue()

  @Serializable
  data class IntValue(val value: Int) : DatasetValue()

  @Serializable
  data class LongValue(val value: Long) : DatasetValue()

  @Serializable
  data class DoubleValue(val value: Double) : DatasetValue()

  @Serializable
  data class FloatValue(val value: Float) : DatasetValue()

  @Serializable
  data class BooleanValue(val value: Boolean) : DatasetValue()

  @Serializable
  data class ListValue(val value: List<DatasetValue?>) : DatasetValue()

  @Serializable
  data class MapValue(val value: Map<String, DatasetValue?>) : DatasetValue()

  @Serializable
  data object NullValue : DatasetValue()

  fun toAny(): Any? = when (this) {
    is StringValue -> value
    is IntValue -> value
    is LongValue -> value
    is DoubleValue -> value
    is FloatValue -> value
    is BooleanValue -> value
    is ListValue -> value.map { it?.toAny() }
    is MapValue -> value.mapValues { it.value?.toAny() }
    is NullValue -> null
  }

  companion object {
    fun fromAny(value: Any?): DatasetValue = when (value) {
      null -> NullValue
      is String -> StringValue(value)
      is Int -> IntValue(value)
      is Long -> LongValue(value)
      is Double -> DoubleValue(value)
      is Float -> FloatValue(value)
      is Boolean -> BooleanValue(value)
      is List<*> -> ListValue(value.map { fromAny(it) })
      is Map<*, *> -> MapValue(value.entries.associate { (k, v) -> k.toString() to fromAny(v) })
      else -> throw IllegalArgumentException("Unsupported type: ${value::class}")
    }
  }
}

fun DatasetRecord.toSerializable(): SerializableDatasetRecord =
  SerializableDatasetRecord(fields.mapValues { DatasetValue.fromAny(it.value) })

@Serializable
data class SerializableDatasetRecord(
  val fields: Map<String, DatasetValue>
) {
  fun toDatasetRecord(): DatasetRecord =
    DatasetRecord(fields.mapValues { it.value.toAny() })
}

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

