package org.jetbrains.ifed.dataset.facade

import org.jetbrains.ifed.dataset.api.*
import java.lang.reflect.Modifier
import java.security.MessageDigest
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.isAccessible
import kotlin.reflect.jvm.javaType
import kotlin.time.Duration.Companion.hours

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

fun DatasetIdentity.Companion.of(clazz: KClass<*>) = of(getDatasetAnnotation(clazz).name, clazz)
fun DatasetIdentity.Companion.of(name: String, clazz: KClass<*>) = of(name, extractFields(clazz))
fun DatasetIdentity.Companion.of(name: String, fields: Map<String, String>) =
  DatasetIdentity(name, schemaVersion(fields))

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

  // Fallback to Java reflection (for ByteBuddy-generated classes)
  return clazz.java.declaredFields
    .filter { !Modifier.isStatic(it.modifiers) }
    .map { field ->
      field.isAccessible = true
      field.name to { record: T -> field.get(record) }
    }
}


fun <T : Any> getDatasetAnnotation(clazz: KClass<T>) = clazz.findAnnotation<Dataset>()
  ?: error("Class ${clazz.qualifiedName} must be annotated with @Dataset")

private fun schemaVersion(fields: Map<String, String>): String {
  val normalized = fields.entries
    .sortedBy { it.key }
    .joinToString(",") { "${it.key}:${it.value}" }
  val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray())
  return digest.take(8).joinToString("") { "%02x".format(it) }
}

private fun extractFields(clazz: KClass<*>): Map<String, String> {
  // Try Kotlin reflection first (works for normal Kotlin classes)
  val props = try {
    clazz.memberProperties.associate { it.name to canonicalTypeName(it.returnType) }
  } catch (_: Exception) {
    null
  }
  if (!props.isNullOrEmpty()) return props

  // Fallback to Java reflection (for ByteBuddy-generated classes)
  return clazz.java.declaredFields
    .filter { !Modifier.isStatic(it.modifiers) }
    .associate { it.name to canonicalTypeName(it.type) }
}

private fun canonicalTypeName(type: KType): String {
  return when (val javaType = type.javaType) {
    is Class<*> -> canonicalTypeName(javaType)
    else -> javaType.typeName
  }
}

@Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
private fun canonicalTypeName(type: Class<*>): String = when (type) {
  Integer::class.java, Int::class.java, Int::class.javaPrimitiveType -> "kotlin.Int"
  java.lang.Long::class.java, Long::class.java, Long::class.javaPrimitiveType -> "kotlin.Long"
  java.lang.Double::class.java, Double::class.java, Double::class.javaPrimitiveType -> "kotlin.Double"
  java.lang.Float::class.java, Float::class.java, Float::class.javaPrimitiveType -> "kotlin.Float"
  java.lang.Boolean::class.java, Boolean::class.java, Boolean::class.javaPrimitiveType -> "kotlin.Boolean"
  java.lang.String::class.java -> "kotlin.String"
  else -> type.kotlin.qualifiedName ?: type.name
}
