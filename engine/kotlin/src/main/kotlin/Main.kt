package org.jetbrains.ifed.engine.kotlin

import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.encodeStructure
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.engine.api.FederateContext
import java.nio.file.Path
import kotlin.reflect.full.createType

fun bs(s: String) = ByteString(s.toByteArray())

class MapBasedObject(val fields: Map<String, Any>)

fun createMapBasedSerializer(fields: Map<String, Any>): KSerializer<MapBasedObject> {
  return object : KSerializer<MapBasedObject> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("DynamicObject") {
      fields.forEach { (key, value) ->
        element(key, serializer(value::class.createType()).descriptor)
      }
    }

    override fun serialize(encoder: Encoder, value: MapBasedObject) {
      encoder.encodeStructure(descriptor) {
        value.fields.entries.forEachIndexed { index, (_, fieldValue) ->
          val fieldSerializer = serializer(fieldValue::class.createType())
          encodeSerializableElement(descriptor, index, fieldSerializer, fieldValue)
        }
      }
    }

    override fun deserialize(decoder: Decoder): MapBasedObject {
      throw NotImplementedError("Deserialization not needed")
    }
  }
}

@OptIn(ExperimentalSerializationApi::class)
suspend fun main() {
  val task = ByteString(
    object {}.javaClass.getResourceAsStream("/task.kts")
      ?.bufferedReader()
      ?.readText()
      ?.toByteArray()
      ?: throw IllegalStateException("Could not find task.kts in resources")
  )

  val events = listOf(mapOf("num1" to 11, "num" to 5)).map { mapItem ->
    val obj = MapBasedObject(mapItem)
    val serializer = createMapBasedSerializer(mapItem)
    val schema = serializer.descriptor.toSchemaMetadata()
    val data = ProtoBuf.encodeToByteArray(serializer, obj)
    val wrapped = SchemaWrappedData(schema, data)
    ByteString(ProtoBuf.encodeToByteArray(SchemaWrappedData.serializer(), wrapped))
  }.asSequence()

  val engine = KotlinAgentEngine()
  engine.federate(
    FederateContext(
      plan = task,
      input = Path.of("/tmp/kotlin.in"),
      output = Path.of("/tmp/kotlin.out"),
      datasets = mapOf("data" to events)
    )
  )
}
