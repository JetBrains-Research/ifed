package org.jetbrains.ifed.dataset.facade

import jdk.internal.org.objectweb.asm.Opcodes
import net.bytebuddy.ByteBuddy
import net.bytebuddy.description.annotation.AnnotationDescription
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy
import org.jetbrains.ifed.dataset.api.Dataset
import kotlin.reflect.KClass

class ParsedDatasetRecordBuilder(
  name: String,
  schema: Map<String, String>,
) {
  companion object {
    private val typeMap = mapOf(
      "Int" to Int::class.java,
      "Long" to Long::class.java,
      "Double" to Double::class.java,
      "Float" to Float::class.java,
      "Boolean" to Boolean::class.java,
      "String" to String::class.java,
    )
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
      val fieldType = typeMap[typeName] ?: error("Unsupported type '$typeName' for field '$fieldName'")
      builder = builder.defineField(fieldName, fieldType, Opcodes.ACC_PUBLIC)
    }

    clazz = builder.make()
      .load(ParsedDatasetRecordBuilder::class.java.classLoader, ClassLoadingStrategy.Default.WRAPPER)
      .loaded.kotlin
  }

  fun createInstance(data: Map<String, Any>): Any {
    val instance = clazz.java.getDeclaredConstructor().newInstaddnce()
    for ((fieldName, value) in data) {
      val field = clazz.java.getField(fieldName)
      field.set(instance, coerceType(value, field.type))
    }
    return instance
  }

  @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
  private fun coerceType(value: Any, targetType: Class<*>): Any = when (targetType) {
    Int::class.java, Integer::class.java -> (value as Number).toInt()
    Long::class.java, java.lang.Long::class.java -> (value as Number).toLong()
    Double::class.java, java.lang.Double::class.java -> (value as Number).toDouble()
    Float::class.java, java.lang.Float::class.java -> (value as Number).toFloat()
    Boolean::class.java, java.lang.Boolean::class.java -> value as Boolean
    String::class.java -> value.toString()
    else -> value
  }
}
