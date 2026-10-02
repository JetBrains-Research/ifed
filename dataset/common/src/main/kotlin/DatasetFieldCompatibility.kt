package org.jetbrains.ifed.dataset.common

private val FIELD_TYPE = Regex("^([a-zA-Z][a-zA-Z0-9.]*)(?:\\[([0-9]+(?:,[0-9]+)*)\\])?$")
private val INTEGER_TYPES = setOf("int8", "int16", "int32", "int64", "uint8", "uint16", "uint32")
private val PYTORCH_WIDENING = mapOf("uint16" to "int32", "uint32" to "int64", "char" to "int32")
private val ARRAY_TYPES = mapOf(
  "kotlin.ByteArray" to "int8", "kotlin.ShortArray" to "int16",
  "kotlin.IntArray" to "int32", "kotlin.LongArray" to "int64",
  "kotlin.FloatArray" to "float32", "kotlin.DoubleArray" to "float64",
  "kotlin.BooleanArray" to "bool",
)

private data class FieldType(val dtype: String, val shape: List<Int>?)

private fun fieldType(type: String): FieldType? {
  ARRAY_TYPES[type]?.let { return FieldType(it, null) }
  val match = FIELD_TYPE.matchEntire(type) ?: return null
  val dtype = when (val name = match.groupValues[1]) {
    "kotlin.Byte" -> "int8"
    "kotlin.Short" -> "int16"
    else -> shortTypeName(name)
  }
  val shape = match.groupValues[2].takeIf { it.isNotEmpty() }?.split(',')?.map {
    it.toIntOrNull()?.takeIf { dimension -> dimension > 0 } ?: return null
  }.orEmpty()
  return FieldType(dtype, shape)
}

fun datasetFieldTypesMatch(required: String, actual: String): Boolean {
  if (required == actual) return true
  val expected = fieldType(required) ?: return false
  val stored = fieldType(actual) ?: return false
  val sameType = expected.dtype == stored.dtype || expected.dtype == PYTORCH_WIDENING[stored.dtype] ||
    (expected.dtype == "categorical" && stored.dtype in INTEGER_TYPES)
  if (!sameType) return false
  // Primitive-array metadata omits dimensions; materialization validates each record's length.
  return when {
    expected.shape == null -> stored.shape == null || stored.shape.isNotEmpty()
    stored.shape == null -> expected.shape.isNotEmpty()
    else -> expected.shape == stored.shape
  }
}
