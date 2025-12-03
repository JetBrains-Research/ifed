package org.jetbrains.ifed.engine.kotlin

import kotlinx.io.bytestring.decodeToString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.*
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.engine.api.AgentEngine
import org.jetbrains.ifed.engine.api.FederateContext
import javax.script.ScriptEngineManager
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor

@Suppress("UNCHECKED_CAST")
fun <T : Any> createSerializer(kClass: kotlin.reflect.KClass<T>): KSerializer<T> {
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
          val prop = kClass.memberProperties.find { it.name == param.name }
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
      )
    }
  }
}

class KotlinAgentEngine : AgentEngine {
  val engine = ScriptEngineManager().getEngineByExtension("kts")
    ?: throw IllegalStateException("Kotlin script engine not found")

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun federate(ctx: FederateContext) {
    val code = ctx.plan.decodeToString()
      .lines()
      .filterNot { it.startsWith("#!") }
      .joinToString("\n")

    engine.eval(code)
    val federateFn = engine.eval("::federate") as kotlin.reflect.KFunction<*>
    val stateArg = federateFn.parameters.first()
    val stateClass = stateArg.type.classifier as kotlin.reflect.KClass<*>
    val serializer = createSerializer(stateClass)
    val state = ProtoBuf.decodeFromByteArray(serializer, ctx.input.toFile().readBytes())
    val data1 = sequenceOf(1, 2, 3)
    val data2 = sequenceOf(4, 5, 6)
    val result = federateFn.call(state, data1, data2)
    ctx.output.toFile().writeBytes(ProtoBuf.encodeToByteArray(serializer, result))
  }
}
