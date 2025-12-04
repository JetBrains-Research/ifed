package org.jetbrains.ifed.engine.kotlin

import kotlinx.io.bytestring.decodeToString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.engine.api.AgentEngine
import org.jetbrains.ifed.engine.api.FederateContext
import javax.script.ScriptEngineManager


class KotlinAgentEngine : AgentEngine {
  private val engine = ScriptEngineManager().getEngineByExtension("kts")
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
    val stateSerializer = createSerializer<Any>(stateArg.type)
    val state = ProtoBuf.decodeFromByteArray(stateSerializer, ctx.input.toFile().readBytes())
    val datasetArgs = federateFn.parameters.drop(1).map { param ->
      val argName = param.name ?: throw IllegalArgumentException("Data parameter must have a name")
      val dataset = ctx.datasets[argName] ?: throw IllegalArgumentException("Dataset '$argName' not found")
      val recordType = param.type.arguments.first().type
        ?: throw IllegalArgumentException("Cannot determine element type for parameter ${param.name}")

      val recordSerializer = createSerializer<Any>(recordType)
      val expectedSchema = recordSerializer.descriptor.toSchemaMetadata()

      dataset.map { record ->
        // Dataset records are ByteString (cast from Any)
        val byteString = record as? kotlinx.io.bytestring.ByteString
          ?: throw IllegalArgumentException(
            "Dataset records must be ByteString, got ${record::class.simpleName}"
          )

        // Deserialize schema wrapper to validate field names match
        val wrapped = ProtoBuf.decodeFromByteArray(SchemaWrappedData.serializer(), byteString.toByteArray())
        validateSchema(wrapped.schema, expectedSchema)

        // Now deserialize the actual data
        ProtoBuf.decodeFromByteArray(recordSerializer, wrapped.data)
      }
    }

    val result = federateFn.call(state, *datasetArgs.toTypedArray())
    @Suppress("UNCHECKED_CAST")
    ctx.output.toFile().writeBytes(ProtoBuf.encodeToByteArray(stateSerializer as KSerializer<Any?>, result))
  }
}
