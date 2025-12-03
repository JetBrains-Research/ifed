package org.jetbrains.ifed.engine.kotlin

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.*
import kotlinx.serialization.serializer
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor

private fun isPrimitive(kClass: kotlin.reflect.KClass<*>) =
  kClass.javaPrimitiveType != null || kClass.java.isPrimitive ||
    kClass in listOf(
    String::class, Boolean::class, Byte::class, Short::class,
    Int::class, Long::class, Float::class, Double::class, Char::class
  )

@Suppress("UNCHECKED_CAST")
fun <T : Any> createSerializer(kType: kotlin.reflect.KType): KSerializer<T> {
  val kClass = kType.classifier as? kotlin.reflect.KClass<*>
    ?: throw IllegalArgumentException("Cannot get KClass for type $kType")

  if (isPrimitive(kClass)) {
    return serializer(kType) as KSerializer<T>
  }

  return object : KSerializer<T> {
    override val descriptor: SerialDescriptor =
      buildClassSerialDescriptor(kClass.qualifiedName ?: kClass.simpleName!!) {
        kClass.primaryConstructor?.parameters?.forEach { param ->
          element(param.name!!, serializer(param.type).descriptor)
        }
      }

    override fun serialize(encoder: Encoder, value: T) {
      encoder.encodeStructure(descriptor) {
        kClass.primaryConstructor?.parameters?.forEachIndexed { index, param ->
          val prop = kClass.memberProperties.find { it.name == param.name } as? kotlin.reflect.KProperty1<T, Any?>
          val fieldValue = prop?.get(value)
          val fieldSerializer = serializer(param.type)
          encodeSerializableElement(descriptor, index, fieldSerializer, fieldValue)
        }
      }
    }

    override fun deserialize(decoder: Decoder): T {
      val values = mutableMapOf<String, Any?>()
      decoder.decodeStructure(descriptor) {
        while (true) {
          val index = decodeElementIndex(descriptor)
          if (index == CompositeDecoder.DECODE_DONE) break
          val param = kClass.primaryConstructor!!.parameters[index]
          val fieldSerializer = serializer(param.type)
          values[param.name!!] = decodeSerializableElement(descriptor, index, fieldSerializer)
        }
      }
      return kClass.primaryConstructor!!.callBy(
        kClass.primaryConstructor!!.parameters.associateWith { values[it.name] }
      ) as T
    }
  }
}
