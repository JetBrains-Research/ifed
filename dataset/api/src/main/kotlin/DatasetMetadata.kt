package org.jetbrains.ifed.dataset.api

import kotlinx.serialization.Serializable
import java.security.MessageDigest
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.javaType

@Serializable
data class DatasetMetadata(
  val name: String,
  val version: String,
) {
  companion object {
    fun of(clazz: KClass<*>) = of(getDatasetAnnotation(clazz).name, clazz)
    fun of(name: String, clazz: KClass<*>) = of(name, extractFields(clazz))
    fun of(name: String, fields: Map<String, String>) = DatasetMetadata(name, schemaVersion(fields))
  }
}

// todo: move to facade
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
    .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
    .associate { it.name to canonicalTypeName(it.type) }
}

fun canonicalTypeName(type: KType): String {
  return when (val javaType = type.javaType) {
    is Class<*> -> canonicalTypeName(javaType)
    else -> javaType.typeName
  }
}

@Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
fun canonicalTypeName(type: Class<*>): String = when (type) {
  Integer::class.java, Int::class.java, Int::class.javaPrimitiveType -> "kotlin.Int"
  java.lang.Long::class.java, Long::class.java, Long::class.javaPrimitiveType -> "kotlin.Long"
  java.lang.Double::class.java, Double::class.java, Double::class.javaPrimitiveType -> "kotlin.Double"
  java.lang.Float::class.java, Float::class.java, Float::class.javaPrimitiveType -> "kotlin.Float"
  java.lang.Boolean::class.java, Boolean::class.java, Boolean::class.javaPrimitiveType -> "kotlin.Boolean"
  java.lang.String::class.java -> "kotlin.String"
  else -> type.kotlin.qualifiedName ?: type.name
}
