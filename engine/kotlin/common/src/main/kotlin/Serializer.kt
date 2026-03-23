package org.jetbrains.ifed.engine.kotlin.common

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.*
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KProperty1
import kotlin.reflect.KType
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor

/**
 * Shared ProtoBuf instance with [encodeDefaults] = true.
 * Protobuf3 omits fields with default values (0, false, empty list, etc.),
 * which breaks the reflection-based [createSerializer] deserializer.
 * This instance ensures all fields are always written to the wire.
 */
@OptIn(ExperimentalSerializationApi::class)
val proto = ProtoBuf { encodeDefaults = true }

private val serializerCache = ConcurrentHashMap<KType, KSerializer<*>>()

private fun isPrimitive(kClass: kotlin.reflect.KClass<*>) =
  kClass.javaPrimitiveType != null || kClass.java.isPrimitive ||
    kClass in listOf(
    String::class, Boolean::class, Byte::class, Short::class,
    Int::class, Long::class, Float::class, Double::class, Char::class
  )

@OptIn(ExperimentalSerializationApi::class)
@Suppress("UNCHECKED_CAST")
fun <T : Any> createSerializer(kType: KType): KSerializer<T> {
  return serializerCache.getOrPut(kType) { buildSerializer<T>(kType) } as KSerializer<T>
}

@OptIn(ExperimentalSerializationApi::class)
@Suppress("UNCHECKED_CAST")
private fun <T : Any> buildSerializer(kType: KType): KSerializer<T> {
  val kClass = kType.classifier as? kotlin.reflect.KClass<*>
    ?: throw IllegalArgumentException("Cannot get KClass for type $kType")

  // Use built-in serializers for primitives, collections, and maps
  if (isPrimitive(kClass) ||
    kClass == List::class || kClass == Set::class || kClass == Map::class ||
    kClass == ArrayList::class || kClass == HashSet::class || kClass == HashMap::class
  ) {
    return serializer(kType) as KSerializer<T>
  }

  val primaryCtor = kClass.primaryConstructor
    ?: throw IllegalArgumentException("Class ${kClass.qualifiedName ?: kClass.simpleName} has no primary constructor")

  // Pre-compute property accessors for serialization (avoid repeated memberProperties lookup)
  val propsByName = kClass.memberProperties.associateBy { it.name }
  val paramProps = primaryCtor.parameters.map { param ->
    param to (propsByName[param.name] as? KProperty1<T, Any?>)
  }
  // Pre-compute field serializers for all parameters
  val fieldSerializers = primaryCtor.parameters.map { param -> createSerializer<Any>(param.type) }

  return object : KSerializer<T> {
    override val descriptor: SerialDescriptor =
      buildClassSerialDescriptor(kClass.qualifiedName ?: kClass.simpleName ?: "anonymous") {
        primaryCtor.parameters.forEachIndexed { index, param ->
          val paramName = param.name
            ?: throw IllegalArgumentException("Parameter at index ${param.index} in ${kClass.qualifiedName} has no name")
          element(paramName, fieldSerializers[index].descriptor)
        }
      }

    override fun serialize(encoder: Encoder, value: T) {
      encoder.encodeStructure(descriptor) {
        paramProps.forEachIndexed { index, (param, prop) ->
          val fieldValue = prop?.get(value)
          val fieldSerializer = fieldSerializers[index]
          if (fieldValue != null) {
            encodeSerializableElement(descriptor, index, fieldSerializer, fieldValue)
          } else if (param.type.isMarkedNullable) {
            encodeNullableSerializableElement(descriptor, index, fieldSerializer, null)
          } else {
            throw IllegalArgumentException("Required field '${param.name}' is missing from $value")
          }
        }
      }
    }

    override fun deserialize(decoder: Decoder): T {
      val values = mutableMapOf<String, Any?>()
      val decodedIndices = mutableSetOf<Int>()

      decoder.decodeStructure(descriptor) {
        while (true) {
          val index = decodeElementIndex(descriptor)
          if (index == CompositeDecoder.DECODE_DONE) break

          decodedIndices.add(index)
          val param = primaryCtor.parameters.getOrNull(index)
            ?: throw IllegalArgumentException(
              "Data contains extra field at index $index not present in ${kClass.qualifiedName}"
            )

          val paramName = param.name
            ?: throw IllegalArgumentException("Parameter at index ${param.index} in ${kClass.qualifiedName} has no name")
          values[paramName] = decodeSerializableElement(descriptor, index, fieldSerializers[index])
        }
      }

      primaryCtor.parameters.forEachIndexed { index, param ->
        if (!param.isOptional && !param.type.isMarkedNullable && index !in decodedIndices) {
          throw IllegalArgumentException(
            "Required field '${param.name}' at index $index is missing from serialized data for ${kClass.qualifiedName}"
          )
        }
      }

      return primaryCtor.callBy(
        primaryCtor.parameters.mapNotNull { param ->
          if (values.containsKey(param.name)) param to values[param.name]
          else null
        }.toMap()
      ) as T
    }
  }
}
