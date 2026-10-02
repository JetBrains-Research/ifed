package org.jetbrains.ifed.dataset.chronicleQueue

import kotlinx.serialization.Serializable
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetEnumValue

@Serializable
sealed class DatasetValue {
  @Serializable data class ByteValue(val value: Byte) : DatasetValue()
  @Serializable data class ShortValue(val value: Short) : DatasetValue()
  @Serializable data class UByteValue(val value: UByte) : DatasetValue()
  @Serializable data class UShortValue(val value: UShort) : DatasetValue()
  @Serializable data class UIntValue(val value: UInt) : DatasetValue()
  @Serializable data class CharValue(val code: Int) : DatasetValue()
  @Serializable data class EnumValue(val name: String, val ordinal: Int) : DatasetValue()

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
    is ByteValue -> value
    is ShortValue -> value
    is UByteValue -> value
    is UShortValue -> value
    is UIntValue -> value
    is CharValue -> code.toChar()
    is EnumValue -> DatasetEnumValue(name, ordinal)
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
      is Byte -> ByteValue(value)
      is Short -> ShortValue(value)
      is UByte -> UByteValue(value)
      is UShort -> UShortValue(value)
      is UInt -> UIntValue(value)
      is Char -> CharValue(value.code)
      is Enum<*> -> EnumValue(value.name, value.ordinal)
      is DatasetEnumValue -> EnumValue(value.name, value.ordinal)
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
