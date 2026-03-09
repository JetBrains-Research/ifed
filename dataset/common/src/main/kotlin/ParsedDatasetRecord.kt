package org.jetbrains.ifed.dataset.common

import net.bytebuddy.ByteBuddy
import net.bytebuddy.description.annotation.AnnotationDescription
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy
import org.jetbrains.ifed.dataset.api.Dataset
import java.lang.reflect.Modifier
import kotlin.reflect.KClass

class ParsedDatasetRecordBuilder(
  name: String,
  schema: Map<String, String>,
) {
  companion object {
    private val TENSOR_PATTERN = Regex("^(float|int)\\w*(?:_tensor)?\\[.+]$")

    private val typeMap = mapOf(
      "int32" to Int::class.java,
      "int64" to Long::class.java,
      "float32" to Float::class.java,
      "float64" to Double::class.java,
      "bool" to Boolean::class.java,
      "string" to String::class.java,
    )

    private fun resolveType(typeName: String): Class<*> {
      typeMap[typeName]?.let { return it }
      if (TENSOR_PATTERN.matches(typeName)) return List::class.java
      error("Unsupported type '$typeName'")
    }
  }

  val clazz: KClass<*>

  init {
    var builder = ByteBuddy()
      .subclass(Any::class.java)
      .name("org.jetbrains.ifed.agent.hive.dynamic.${name.replaceFirstChar { it.uppercase() }}Record")
      .annotateType(
        AnnotationDescription.Builder.ofType(Dataset::class.java)
          .define("name", name)
          .build()
      )

    for ((fieldName, typeName) in schema) {
      val fieldType = resolveType(typeName)
      builder = builder.defineField(fieldName, fieldType, Modifier.PUBLIC)
    }

    clazz = builder.make()
      .load(ParsedDatasetRecordBuilder::class.java.classLoader, ClassLoadingStrategy.Default.WRAPPER)
      .loaded.kotlin
  }

  fun createInstance(data: Map<String, Any>): Any {
    val instance = clazz.java.getDeclaredConstructor().newInstance()
    for ((fieldName, value) in data) {
      val field = clazz.java.getField(fieldName)
      field.set(instance, coerceType(value, field.type))
    }
    return instance
  }

  @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
  private fun coerceType(value: Any, targetType: Class<*>): Any = when {
    targetType == Int::class.java || targetType == Integer::class.java -> (value as Number).toInt()
    targetType == Long::class.java || targetType == java.lang.Long::class.java -> (value as Number).toLong()
    targetType == Double::class.java || targetType == java.lang.Double::class.java -> (value as Number).toDouble()
    targetType == Float::class.java || targetType == java.lang.Float::class.java -> (value as Number).toFloat()
    targetType == Boolean::class.java || targetType == java.lang.Boolean::class.java -> value as Boolean
    targetType == String::class.java -> value.toString()
    List::class.java.isAssignableFrom(targetType) && value is List<*> ->
      value.map { (it as Number).toDouble() }

    else -> value
  }
}
