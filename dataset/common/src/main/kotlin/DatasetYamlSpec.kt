package org.jetbrains.ifed.dataset.common

data class DatasetYamlSpec(
  val name: String = "",
  val schema: Map<String, String> = emptyMap(),
  val retention: RetentionSpec = RetentionSpec(),
  val data: List<Map<String, Any>>? = null,
  val dataRef: String? = null,
) {
  data class RetentionSpec(
    val maxSizeBytes: Long? = null,
    val maxAgeHours: Long? = null,
    val maxWriteRpm: Long? = null,
  )
}

private val SHORT_TYPE_MAP = mapOf(
  "Int" to "kotlin.Int",
  "Long" to "kotlin.Long",
  "Float" to "kotlin.Float",
  "Double" to "kotlin.Double",
  "String" to "kotlin.String",
  "Boolean" to "kotlin.Boolean",
)

private val ALLOWED_TYPE_PATTERN = Regex("^[a-zA-Z][a-zA-Z0-9.]*$")

fun canonicalTypeName(shortName: String): String {
  SHORT_TYPE_MAP[shortName]?.let { return it }
  require(shortName.matches(ALLOWED_TYPE_PATTERN)) {
    "Invalid type name: '$shortName'. Use one of: ${SHORT_TYPE_MAP.keys.joinToString()}"
  }
  return shortName
}
