package org.jetbrains.ifed.engine.kotlin

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.*
import kotlinx.serialization.serializer
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor

@Serializable
data class SchemaMetadata(val fieldNames: List<String>)

@Serializable
data class SchemaWrappedData(val schema: SchemaMetadata, val data: ByteArray) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is SchemaWrappedData) return false
    if (schema != other.schema) return false
    return data.contentEquals(other.data)
  }

  override fun hashCode(): Int {
    var result = schema.hashCode()
    result = 31 * result + data.contentHashCode()
    return result
  }
}

fun SerialDescriptor.toSchemaMetadata(): SchemaMetadata {
  return SchemaMetadata(
    fieldNames = (0 until elementsCount).map { getElementName(it) }
  )
}

fun validateSchema(serialized: SchemaMetadata, expected: SchemaMetadata) {
  if (serialized.fieldNames.size != expected.fieldNames.size) {
    throw IllegalArgumentException(
      "Schema field count mismatch: serialized has ${serialized.fieldNames.size} fields " +
        "but expected ${expected.fieldNames.size} fields"
    )
  }

  serialized.fieldNames.forEachIndexed { index, serializedName ->
    val expectedName = expected.fieldNames[index]
    if (serializedName != expectedName) {
      // todo: better error messages for script runners
      throw IllegalArgumentException(
        "Schema field name mismatch at position $index: " +
          "serialized has '$serializedName' but expected '$expectedName'"
      )
    }
  }
}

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
      val decodedIndices = mutableSetOf<Int>()

      decoder.decodeStructure(descriptor) {
        while (true) {
          val index = decodeElementIndex(descriptor)
          if (index == CompositeDecoder.DECODE_DONE) break

          decodedIndices.add(index)
          val param = kClass.primaryConstructor!!.parameters.getOrNull(index)
            ?: throw IllegalArgumentException(
              "Data contains extra field at index $index not present in ${kClass.qualifiedName}"
            )

          val fieldSerializer = serializer(param.type)
          values[param.name!!] = decodeSerializableElement(descriptor, index, fieldSerializer)
        }
      }

      kClass.primaryConstructor!!.parameters.forEachIndexed { index, param ->
        if (!param.isOptional && index !in decodedIndices) {
          throw IllegalArgumentException(
            "Required field '${param.name}' at index $index is missing from serialized data for ${kClass.qualifiedName}"
          )
        }
      }

      return kClass.primaryConstructor!!.callBy(
        kClass.primaryConstructor!!.parameters.mapNotNull { param ->
          if (values.containsKey(param.name)) param to values[param.name]
          else null
        }.toMap()
      ) as T
    }
  }
}
