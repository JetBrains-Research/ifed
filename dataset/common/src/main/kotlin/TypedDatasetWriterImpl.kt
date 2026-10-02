package org.jetbrains.ifed.dataset.common

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.ifed.dataset.api.*
import java.lang.reflect.Modifier
import kotlin.reflect.KClass
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.isAccessible
import kotlin.time.Duration.Companion.hours

class TypedDatasetWriterImpl<T : Any>(
  clazz: KClass<T>,
  datasets: DatasetStorage,
  retention: RetentionPolicy,
) : TypedDatasetWriter<T> {

  override val version: String
  private val mutex = Mutex()
  private val delegate: DatasetWriter
  private val getters: Array<(T) -> Any?>
  private val values: Array<Any?>
  private val mapView: ArrayBackedMap

  @Volatile
  private var closed = false

  init {
    val annotation = clazz.findAnnotation<Dataset>() ?: error("Class ${clazz.qualifiedName} without @Dataset")
    val id = DatasetIdentity.of(annotation.name, clazz)
    val fieldExtractors = buildFieldExtractors(clazz)
    val names = Array(fieldExtractors.size) { fieldExtractors[it].first }
    val resolvedRetention = resolveRetention(annotation, retention)

    val fieldSchema = extractFields(clazz)
    version = id.version
    delegate = datasets.openToWrite(DatasetMetadata(id, resolvedRetention, fieldSchema))
    getters = Array(fieldExtractors.size) { fieldExtractors[it].second }
    values = Array(fieldExtractors.size) { null }
    mapView = ArrayBackedMap(names, values)
  }

  override suspend fun write(record: T) {
    // values and mapView are reused per record, so two writers would otherwise persist a mixed record
    mutex.withLock {
      check(!closed) { "Dataset writer for '$version' is closed" }
      for (i in getters.indices) {
        values[i] = getters[i](record)
      }

      try {
        delegate.write(DatasetRecord(mapView))
      } catch (e: Exception) {
        // close() ran under us: report our own contract, not the storage layer's internals
        if (closed) throw IllegalStateException("Dataset writer for '$version' was closed during a write", e)
        throw e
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

fun DatasetIdentity.Companion.of(clazz: KClass<*>) = of(getDatasetAnnotation(clazz).name, clazz)
fun DatasetIdentity.Companion.of(name: String, clazz: KClass<*>) = of(name, extractFields(clazz))

private fun resolveRetention(ann: Dataset, global: RetentionPolicy) = RetentionPolicy(
  maxSizeBytes = if (ann.maxSizeBytes >= 0) ann.maxSizeBytes else global.maxSizeBytes,
  maxAge = if (ann.maxAgeHours >= 0) ann.maxAgeHours.hours else global.maxAge,
  maxWriteRpm = global.maxWriteRpm,
)

private fun <T : Any> buildFieldExtractors(clazz: KClass<T>): List<Pair<String, (T) -> Any?>> {
  // Try Kotlin reflection first
  val props = try {
    clazz.memberProperties.toList()
  } catch (_: Exception) {
    null
  }

  if (!props.isNullOrEmpty()) {
    return props.map { prop ->
      @Suppress("UNCHECKED_CAST")
      val p = prop
      p.isAccessible = true
      p.name to { record: T -> p.get(record) }
    }
  }

  // Fallback to Java reflection when Kotlin reflection exposes no properties
  return clazz.java.declaredFields
    .filter { !Modifier.isStatic(it.modifiers) }
    .map { field ->
      field.isAccessible = true
      field.name to { record: T -> field.get(record) }
    }
}


fun <T : Any> getDatasetAnnotation(clazz: KClass<T>) = clazz.findAnnotation<Dataset>()
  ?: error("Class ${clazz.qualifiedName} must be annotated with @Dataset")

private fun extractFields(clazz: KClass<*>): Map<String, String> {
  val props = try { clazz.memberProperties.toList() } catch (_: Exception) { emptyList() }
  if (props.isNotEmpty()) return props.associate { prop ->
    prop.name to supportedType(clazz, prop.name, prop.returnType.classifier as? KClass<*>)
  }
  return clazz.java.declaredFields.filter { !Modifier.isStatic(it.modifiers) }.associate {
    it.name to supportedType(clazz, it.name, it.type.kotlin)
  }
}

private fun supportedType(dataset: KClass<*>, field: String, type: KClass<*>?): String {
  if (type?.java?.isEnum == true) return "categorical"
  require(type in setOf(Byte::class, Short::class, Int::class, Long::class,
    UByte::class, UShort::class, UInt::class, Char::class, Float::class, Double::class,
    Boolean::class, String::class)) {
    "Dataset '${getDatasetAnnotation(dataset).name}' field '$field' has unsupported type '${type?.qualifiedName ?: "unknown"}'"
  }
  return requireNotNull(type?.qualifiedName)
}
