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
    private const val MAX_WARNINGS = 128
  }

  private val mutex = Mutex()
  private val warnedFields = HashSet<String>()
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
      require(FIELD_NAME_PATTERN.matches(field)) {
        "Dataset '$name' field name '$field' must match ${FIELD_NAME_PATTERN.pattern}"
      }
      val declared = schema.getValue(field)
      DeclaredColumn(field, canonicalTypeName(declared), scalarCoercer(name, field, declared))
    }
    val types = LinkedHashMap<String, String>(columns.size)
    for (column in columns) types[column.field] = column.canonical
    val id = DatasetIdentity.of(name, types)
    values = arrayOfNulls(columns.size)
    mapView = ArrayBackedMap(Array(columns.size) { columns[it].field }, values)
    delegate = datasets.openToWrite(DatasetMetadata(id, retention, types))
  }

  // the record is projected onto the declared schema: undeclared keys are not stored
  override suspend fun write(fields: Map<String, Any?>) {
    mutex.withLock {
      check(!closed) { "Declared dataset writer for '$name' is closed" }
      try {
        for (i in columns.indices) {
          val column = columns[i]
          // an absent or null field is stored as a null; the reader turns it into a zero plus a null mask
          val raw = fields[column.field]
          if (raw == null) {
            values[i] = null
            continue
          }
          // a value the declared type cannot hold is missing data too, but a schema typo must stay visible
          val coerced = column.coerce(raw)
          if (coerced == null) warnUncoercible(column.field, column.canonical, raw)
          values[i] = coerced
        }
        try {
          delegate.write(DatasetRecord(mapView))
        } catch (e: Exception) {
          // close() ran under us: report our own contract, not the storage layer's internals
          if (closed) throw IllegalStateException("Declared dataset writer for '$name' was closed during a write", e)
          throw e
        }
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

  // a schema typo would otherwise be indistinguishable from missing data; capped, and once per field and type
  private fun warnUncoercible(field: String, declared: String, value: Any) {
    val type = value::class.java.name
    if (warnedFields.size >= MAX_WARNINGS || !warnedFields.add("$field:$type")) return
    log.warn("Dataset '{}' stores null for field '{}': declared {}, got {}", name, field, declared, type)
  }
}

// coerce returns null when the value does not satisfy the declaration, which is stored as a null
private class DeclaredColumn(val field: String, val canonical: String, val coerce: (Any) -> Any?)

// an unsupported declaration is a caller error, not bad data, so it fails when the writer is built
private fun scalarCoercer(dataset: String, field: String, declared: String): (Any) -> Any? =
  when (canonicalTypeName(declared)) {
    // ranges mirror DatasetMaterializer.intInRange, so the writer never stores what the reader will reject
    "kotlin.Int" -> narrowed(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
    "kotlin.Byte" -> { v -> integral(v, -128, 127)?.toByte() }
    "kotlin.Short" -> { v -> integral(v, -32768, 32767)?.toShort() }
    "kotlin.UByte" -> { v -> integral(v, 0, 255)?.toUByte() }
    "kotlin.UShort" -> { v -> integral(v, 0, 65535)?.toUShort() }
    "kotlin.UInt" -> { v -> integral(v, 0, 4294967295)?.toUInt() }
    "kotlin.Char" -> { v -> v as? Char }
    "categorical" -> { v -> (v as? Enum<*>) ?: integral(v, 0, Long.MAX_VALUE) }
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
    is UByte -> value.toLong()
    is UShort -> value.toLong()
    is UInt -> value.toLong()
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
