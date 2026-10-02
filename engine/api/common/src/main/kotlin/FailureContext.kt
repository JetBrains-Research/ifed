package org.jetbrains.ifed.engine.api.common

import com.fasterxml.jackson.databind.DeserializationFeature
import org.jetbrains.ifed.common.serialize.jsonMapper
import org.jetbrains.ifed.common.std.NoArg

enum class DiagnosticSubject { DATASET_FIELD, SOURCE_OUTPUT, MODEL_PARAMETER, MODEL_BUFFER }
enum class DiagnosticType { FLOAT16, BFLOAT16, FLOAT32, FLOAT64, COMPLEX32, COMPLEX64, COMPLEX128, INT8, INT16, INT32, INT64, UINT8, UINT16, UINT32, CHAR, BOOL, STRING, UNKNOWN }

@NoArg
data class SourceLocation(val file: String, val function: String, val line: Int) {
  fun valid(): Boolean = file.length <= 256 && file.split('/').all {
    it != "." && it != ".." && it.matches(Regex("[A-Za-z0-9_.-]+"))
  } && diagnosticName(function) && line in 1..10_000_000
}

@NoArg
data class DiagnosticField(val kind: DiagnosticSubject, val dataset: String?, val name: String) {
  fun valid(): Boolean = diagnosticName(name) && (dataset == null || diagnosticName(dataset)) &&
    (kind == DiagnosticSubject.DATASET_FIELD || dataset == null)
  fun key(): String = "${kind.name}:${dataset.orEmpty()}:$name"
  fun label(): String = when (kind) {
    DiagnosticSubject.SOURCE_OUTPUT -> "source[\"$name\"]"
    DiagnosticSubject.MODEL_PARAMETER -> "parameter[\"$name\"]"
    DiagnosticSubject.MODEL_BUFFER -> "buffer[\"$name\"]"
    DiagnosticSubject.DATASET_FIELD -> listOfNotNull(dataset, name).joinToString(".")
  }
}

@NoArg
data class TensorDescription(val dtype: DiagnosticType, val shape: List<Long>?) {
  fun valid(): Boolean = shape == null || (shape.size <= 16 && shape.all { it >= 0 })
  fun display(): String = dtype.name.lowercase() + (shape?.joinToString(", ", "[", "]") ?: "[?]")
}

@NoArg
data class FieldObservation(val field: DiagnosticField, val expected: TensorDescription?, val actual: TensorDescription?) {
  fun valid(): Boolean = field.valid() && expected?.valid() != false && actual?.valid() != false
}

@NoArg
data class FailureContext(val location: SourceLocation?, val fields: List<FieldObservation>, val retriesExhausted: Boolean?) {
  constructor(location: SourceLocation?, fields: List<FieldObservation>) : this(location, fields, null)
  fun valid(): Boolean = location?.valid() != false && fields.size <= MAX_FIELDS && fields.all { it.valid() } &&
    fields.map { it.field }.distinct().size == fields.size
  fun canonical(): FailureContext = copy(fields = fields.sortedBy { it.field.key() })

  companion object {
    const val MAX_FIELDS = 8
    const val MAX_BYTES = 32768
  }
}

private fun diagnosticName(value: String): Boolean = value.matches(Regex("[A-Za-z_][A-Za-z0-9_.-]{0,127}"))
private val contextMapper = jsonMapper()
  .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
  .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)

fun encodeFailureContext(context: FailureContext?): String =
  context?.takeIf { it.valid() }?.canonical()?.let { contextMapper.writeValueAsString(it) } ?: ""

fun decodeFailureContext(json: String): FailureContext? = try {
  if (json.length > FailureContext.MAX_BYTES || json.isEmpty()) null
  else contextMapper.readValue(json, FailureContext::class.java).takeIf { it.valid() }?.canonical()
} catch (_: Exception) { null }

class DatasetFieldFailure(
  override val context: FailureContext,
  override val stage: ExecutionStage,
  cause: Throwable,
) : IllegalArgumentException(FailureReason.DATASET_FIELD_INVALID.description, cause), DiagnosedFailure {
  override val reason = FailureReason.DATASET_FIELD_INVALID
}

fun describeDiagnosticValue(value: Any?): TensorDescription = describeDiagnosticValue(value, 0, intArrayOf(256))

private fun describeDiagnosticValue(value: Any?, depth: Int, budget: IntArray): TensorDescription {
  if (depth >= 16 || budget[0]-- <= 0) return TensorDescription(DiagnosticType.UNKNOWN, null)
  val scalar = when (value) {
    is Float -> DiagnosticType.FLOAT32
    is Double -> DiagnosticType.FLOAT64
    is Byte -> DiagnosticType.INT8
    is Short -> DiagnosticType.INT16
    is Int -> DiagnosticType.INT32
    is Long -> DiagnosticType.INT64
    is UByte -> DiagnosticType.UINT8
    is UShort -> DiagnosticType.UINT16
    is UInt -> DiagnosticType.UINT32
    is Char -> DiagnosticType.CHAR
    is Enum<*>, is org.jetbrains.ifed.dataset.api.DatasetEnumValue -> DiagnosticType.INT64
    is Boolean -> DiagnosticType.BOOL
    is String -> DiagnosticType.STRING
    else -> null
  }
  if (scalar != null) return TensorDescription(scalar, emptyList())
  val array = when (value) {
    is FloatArray -> DiagnosticType.FLOAT32 to value.size
    is DoubleArray -> DiagnosticType.FLOAT64 to value.size
    is IntArray -> DiagnosticType.INT32 to value.size
    is LongArray -> DiagnosticType.INT64 to value.size
    is ShortArray -> DiagnosticType.INT16 to value.size
    is ByteArray -> DiagnosticType.INT8 to value.size
    is BooleanArray -> DiagnosticType.BOOL to value.size
    else -> null
  }
  if (array != null) return TensorDescription(array.first, listOf(array.second.toLong()))
  val values = when (value) { is List<*> -> value; is Array<*> -> value.asList(); else -> null }
    ?: return TensorDescription(DiagnosticType.UNKNOWN, null)
  if (values.isEmpty() || values.size > 64) return TensorDescription(DiagnosticType.UNKNOWN, listOf(values.size.toLong()))
  val elements = values.map { describeDiagnosticValue(it, depth + 1, budget) }
  val dtype = elements.map { it.dtype }.distinct().singleOrNull() ?: DiagnosticType.UNKNOWN
  val shape = elements.map { it.shape }.distinct().singleOrNull()
  return TensorDescription(dtype, shape?.let { listOf(values.size.toLong()) + it })
}
