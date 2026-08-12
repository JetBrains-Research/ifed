package org.jetbrains.ifed.dataset.common

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.ifed.dataset.api.*

class DeclaredDatasetWriterImpl(
  private val name: String,
  schema: Map<String, String>,
  datasets: DatasetStorage,
  retention: RetentionPolicy,
) : DynamicDatasetWriter {
  private val mutex = Mutex()
  private val columns: List<DeclaredColumn>
  private val delegate: DatasetWriter
  private val values: Array<Any?>
  private val mapView: ArrayBackedMap

  @Volatile
  private var closed = false

  init {
    require(schema.isNotEmpty()) { "Dataset '$name' must declare at least one field" }
    // sorted so .meta field order does not depend on how the caller built the schema map
    columns = schema.keys.sorted().map { field ->
      require(isValidFieldName(field)) {
        "Dataset '$name' field name '$field' must match ${FIELD_NAME_PATTERN.pattern}"
      }
      DeclaredColumn(field, declaredType(name, field, schema.getValue(field)))
    }
    val canonical = LinkedHashMap<String, String>(columns.size)
    for (column in columns) canonical[column.field] = column.type.canonical
    val id = DatasetIdentity.of(name, canonical)
    values = arrayOfNulls(columns.size)
    mapView = ArrayBackedMap(Array(columns.size) { columns[it].field }, values)
    delegate = datasets.openToWrite(DatasetMetadata(id, retention, canonical))
  }

  // the record is projected onto the declared schema: undeclared keys are not stored
  override suspend fun write(fields: Map<String, Any?>) {
    mutex.withLock {
      check(!closed) { "Declared dataset writer for '$name' is closed" }
      try {
        for (i in columns.indices) {
          val column = columns[i]
          // the caller declared this schema, so a record that violates it is their error, not bad data
          val raw = fields[column.field]
            ?: throw IllegalArgumentException("Dataset '$name' record is missing declared field '${column.field}'")
          values[i] = column.type.coerce(raw) ?: throw IllegalArgumentException(
            "Dataset '$name' field '${column.field}' is declared ${column.type.canonical}, got ${raw::class.java.name}"
          )
        }
        delegate.write(DatasetRecord(mapView))
      } finally {
        // clear references to allow GC of record values
        values.fill(null)
      }
    }
  }

  override fun close() {
    closed = true
    delegate.close()
  }
}

private class DeclaredColumn(val field: String, val type: DeclaredType)

private class DeclaredType(val canonical: String, private val element: (Any) -> Any?, private val size: Int?) {
  // null means the value does not satisfy the declaration, which the caller reports as an error
  fun coerce(value: Any): Any? {
    if (size == null) return element(value)
    val list = value as? List<*> ?: return null
    if (list.size != size) return null
    val out = ArrayList<Any>(size)
    for (item in list) out.add(element(item ?: return null) ?: return null)
    return out
  }
}

private val TENSOR = Regex("^([a-zA-Z][a-zA-Z0-9]*)\\[([0-9]+(?:,[0-9]+)*)]$")

private fun declaredType(dataset: String, field: String, declared: String): DeclaredType {
  TENSOR.matchEntire(declared)?.let { match ->
    val size = match.groupValues[2].split(",").fold(1) { acc, dim -> acc * dim.toInt() }
    return DeclaredType(declared, scalarCoercer(dataset, field, match.groupValues[1]), size)
  }
  return DeclaredType(canonicalTypeName(declared), scalarCoercer(dataset, field, declared), null)
}

// an unsupported declaration is a caller error, not bad data, so it fails when the writer is built
private fun scalarCoercer(dataset: String, field: String, declared: String): (Any) -> Any? =
  when (canonicalTypeName(declared)) {
    // ranges mirror DatasetMaterializer.intInRange, so the writer never stores what the reader will reject
    "kotlin.Int" -> narrowed(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
    // the narrow widths have no canonical name of their own; safetensors columns arrive with them
    "int8" -> narrowed(Byte.MIN_VALUE.toLong(), Byte.MAX_VALUE.toLong())
    "int16" -> narrowed(Short.MIN_VALUE.toLong(), Short.MAX_VALUE.toLong())
    "uint8" -> narrowed(0, 255)
    "kotlin.Long" -> { v -> integral(v, Long.MIN_VALUE, Long.MAX_VALUE) }
    "kotlin.Float", "float16", "bfloat16" -> { v -> (v as? Number)?.toFloat() }
    "kotlin.Double" -> { v -> (v as? Number)?.toDouble() }
    "kotlin.Boolean" -> { v -> v as? Boolean }
    "kotlin.String" -> { v -> v as? String ?: (v as? Enum<*>)?.name ?: (v as? CharSequence)?.toString() }
    else -> throw IllegalArgumentException("Dataset '$dataset' field '$field' has unsupported type '$declared'")
  }

private fun narrowed(min: Long, max: Long): (Any) -> Any? = { v -> integral(v, min, max)?.toInt() }

// fractional input still truncates, as it does downstream; only a value the declared range cannot hold is rejected
private fun integral(value: Any, min: Long, max: Long): Long? {
  val long = when (value) {
    is Byte, is Short, is Int, is Long -> (value as Number).toLong()
    is Float, is Double -> {
      val d = (value as Number).toDouble()
      // NaN and infinity have no integer meaning, and a double past Long saturates rather than wrapping
      if (!d.isFinite() || d < Long.MIN_VALUE.toDouble() || d > Long.MAX_VALUE.toDouble()) return null
      d.toLong()
    }
    // BigInteger and friends wrap silently on toLong(), so they are not accepted at all
    else -> return null
  }
  return if (long in min..max) long else null
}
