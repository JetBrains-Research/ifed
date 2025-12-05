package org.jetbrains.ifed.engine.kotlin

import kotlinx.io.bytestring.decodeToString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.engine.api.AgentEngine
import org.jetbrains.ifed.engine.api.FederateContext
import javax.script.ScriptEngineManager
import kotlin.reflect.full.primaryConstructor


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

      val recordClass = recordType.classifier as kotlin.reflect.KClass<*>
      val constructor = recordClass.primaryConstructor
        ?: throw IllegalArgumentException("Record type must have a primary constructor")

      dataset.map { record ->
        val args = constructor.parameters.associate { param ->
          val fieldName = param.name ?: throw IllegalArgumentException("Parameter must have a name")
          if (record.fields.containsKey(fieldName)) {
            param to record.fields[fieldName]
          } else {
            // todo: better error message: offer similar alternatives
            throw IllegalArgumentException("Dataset record does not contain field '$fieldName'")
          }
        }

        constructor.callBy(args)
      }
    }

    val result = federateFn.call(state, *datasetArgs.toTypedArray())
      ?: throw IllegalStateException("federate() returned null")
    ctx.output.toFile().writeBytes(ProtoBuf.encodeToByteArray(stateSerializer, result))
  }
}
