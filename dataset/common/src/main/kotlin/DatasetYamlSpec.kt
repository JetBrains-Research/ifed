package org.jetbrains.ifed.dataset.common

interface DatasetSpec {
  val name: String
  val schema: Map<String, String>
}

data class DatasetYamlSpec(
  override val name: String = "",
  override val schema: Map<String, String> = emptyMap(),
  val retention: RetentionSpec = RetentionSpec(),
  val values: List<Map<String, Any>>? = null,
  val path: String? = null,
  val url: String? = null,
  val format: String? = null,
  val limit: Int? = null,
) : DatasetSpec {
  data class RetentionSpec(
    val maxSizeBytes: Long? = null,
    val maxAgeHours: Long? = null,
    val maxWriteRpm: Long? = null,
  )
}

private val SHORT_TYPE_MAP = mapOf(
  "int8" to "kotlin.Byte",
  "int16" to "kotlin.Short",
  "uint8" to "kotlin.UByte",
  "uint16" to "kotlin.UShort",
  "uint32" to "kotlin.UInt",
  "char" to "kotlin.Char",
  "int32" to "kotlin.Int",
  "int64" to "kotlin.Long",
  "float32" to "kotlin.Float",
  "float64" to "kotlin.Double",
  "string" to "kotlin.String",
  "bool" to "kotlin.Boolean",
)

private val CANONICAL_TO_SHORT = SHORT_TYPE_MAP.entries.associate { (k, v) -> v to k }

val ALLOWED_TYPE_PATTERN = Regex("^[a-zA-Z][a-zA-Z0-9.\\[\\],]*$")

// generated telemetry names run long; past MAX_REPORTED_FIELD_TEXT the dataset still works but drops out of browse
val FIELD_NAME_PATTERN = Regex("^[a-zA-Z_][a-zA-Z0-9_]{0,1023}$")

fun canonicalTypeName(shortName: String): String {
  SHORT_TYPE_MAP[shortName]?.let { return it }
  require(shortName.matches(ALLOWED_TYPE_PATTERN)) {
    "Invalid type name: '$shortName'. Use one of: ${SHORT_TYPE_MAP.keys.joinToString()}"
  }
  return shortName
}

fun shortTypeName(canonical: String): String {
  CANONICAL_TO_SHORT[canonical]?.let { return it }
  return canonical
}
