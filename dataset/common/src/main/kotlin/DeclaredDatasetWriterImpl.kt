package org.jetbrains.ifed.dataset.common

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.ifed.dataset.api.*
import org.slf4j.LoggerFactory

class DeclaredDatasetWriterImpl(
  private val name: String,
  schema: Map<String, String>,
  datasets: DatasetStorage,
  retention: RetentionPolicy,
) : DynamicDatasetWriter {
  companion object {
    private val log = LoggerFactory.getLogger(DeclaredDatasetWriterImpl::class.java)
  }

  private val mutex = Mutex()
  private val omissions = OmissionLog(name, log)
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
      for (i in columns.indices) {
        val column = columns[i]
        val raw = fields[column.field]
        if (raw == null) {
          omissions.warnMissingField(column.field)
          values.fill(null)
          return
        }
        val coerced = column.type.coerce(raw)
        if (coerced == null) {
          omissions.warnUncoercible(column.field, column.type.canonical, raw)
          values.fill(null)
          return
        }
        values[i] = coerced
      }
      try {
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
  // null means the value does not satisfy the declaration, which drops the whole record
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
    // the narrow widths have no canonical name of their own; safetensors columns arrive with them
    "kotlin.Int", "int8", "int16", "uint8" -> { v -> (v as? Number)?.toInt() }
    "kotlin.Long" -> { v -> (v as? Number)?.toLong() }
    "kotlin.Float", "float16", "bfloat16" -> { v -> (v as? Number)?.toFloat() }
    "kotlin.Double" -> { v -> (v as? Number)?.toDouble() }
    "kotlin.Boolean" -> { v -> v as? Boolean }
    "kotlin.String" -> { v -> v as? String ?: (v as? Enum<*>)?.name ?: (v as? CharSequence)?.toString() }
    else -> throw IllegalArgumentException("Dataset '$dataset' field '$field' has unsupported type '$declared'")
  }
