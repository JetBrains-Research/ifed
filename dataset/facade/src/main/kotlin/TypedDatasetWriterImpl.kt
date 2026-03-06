package org.jetbrains.ifed.dataset.facade

import org.jetbrains.ifed.dataset.api.*
import java.lang.reflect.Modifier
import java.time.Duration
import kotlin.reflect.KClass
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.isAccessible

// todo: move TypedDatasetWriter and ann to api, include api to agent
class TypedDatasetWriterImpl<T : Any>(
  clazz: KClass<T>,
  datasets: DatasetStorage,
  retention: RetentionPolicy,
) : TypedDatasetWriter<T> {

  override val version: String
  private val delegate: DatasetWriter
  private val getters: Array<(T) -> Any?>
  private val values: Array<Any?>
  private val mapView: ArrayBackedMap

  init {
    val annotation = clazz.findAnnotation<Dataset>() ?: error("Class ${clazz.qualifiedName} without @Dataset")
    val metadata = DatasetMetadata.of(annotation.name, clazz)
    val fieldExtractors = buildFieldExtractors(clazz)
    val names = Array(fieldExtractors.size) { fieldExtractors[it].first }
    val retention = resolveRetention(annotation, retention)

    version = metadata.version
    delegate = datasets.openToWrite(metadata, retention)
    getters = Array(fieldExtractors.size) { fieldExtractors[it].second }
    values = Array(fieldExtractors.size) { null }
    mapView = ArrayBackedMap(names, values)
  }

  override suspend fun write(record: T) {
    for (i in getters.indices) {
      values[i] = getters[i](record)
    }

    try {
      delegate.write(DatasetRecord(mapView))
    } finally {
      // clear references to allow GC of record values
      values.fill(null)
    }
  }

  override fun close() {
    delegate.close()
  }
}

private fun resolveRetention(ann: Dataset, global: RetentionPolicy) = RetentionPolicy(
  maxSizeBytes = if (ann.maxSizeBytes >= 0) ann.maxSizeBytes else global.maxSizeBytes,
  maxAge = if (ann.maxAgeHours >= 0) Duration.ofHours(ann.maxAgeHours) else global.maxAge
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

  // Fallback to Java reflection (for ByteBuddy-generated classes)
  return clazz.java.declaredFields
    .filter { !Modifier.isStatic(it.modifiers) }
    .map { field ->
      field.isAccessible = true
      field.name to { record: T -> field.get(record) }
    }
}
