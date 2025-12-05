package org.jetbrains.ifed.engine.kotlin

import kotlinx.io.bytestring.decodeToString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.engine.api.AgentEngine
import org.jetbrains.ifed.engine.api.FederateContext
import javax.script.ScriptEngineManager
import kotlin.reflect.KClass
import kotlin.reflect.KParameter
import kotlin.reflect.full.primaryConstructor

class KotlinAgentEngine : AgentEngine {
  private val engine = ScriptEngineManager().getEngineByExtension("kts")
    ?: throw IllegalStateException("Kotlin script engine not found")

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun federate(ctx: FederateContext) {
    val code = ctx.plan.decodeToString().lines().filterNot { it.startsWith("#!") }.joinToString("\n")
    engine.eval(code)
    val federateFn = engine.eval("::federate") as kotlin.reflect.KFunction<*>
    val stateArg = federateFn.parameters.first()
    val stateSerializer = createSerializer<Any>(stateArg.type)
    val state = ProtoBuf.decodeFromByteArray(stateSerializer, ctx.input.toFile().readBytes())
    val datasetArgs = federateFn.parameters.drop(1).map { datasetArg ->
      val datasetName = datasetArg.name ?: throw IllegalArgumentException("Dataset arg has no name")
      val dataset = ctx.datasets[datasetName] ?: throw IllegalArgumentException("Dataset '$datasetName' is not mapped")
      val recordType = datasetArg.type.arguments.first().type
        ?: throw IllegalArgumentException("Cannot determine element type for parameter ${datasetArg.name}")

      val recordClass = recordType.classifier as KClass<*>
      val recordTypeName = getTypeName(recordClass)
      val recordCtor =
        recordClass.primaryConstructor ?: throw IllegalArgumentException("$recordTypeName has no constructor")

      dataset.map { record ->
        val args = recordCtor.parameters.mapNotNull { param ->
          val fieldValue = makeStructField(recordClass, param, record)
          if (fieldValue != null) {
            param to fieldValue
          } else {
            null
          }
        }.toMap()
        recordCtor.callBy(args)
      }
    }

    val result = federateFn.call(state, *datasetArgs.toTypedArray())
      ?: throw IllegalStateException("federate() returned null")
    ctx.output.toFile().writeBytes(ProtoBuf.encodeToByteArray(stateSerializer, result))
  }

  private fun makeStructField(targetStruct: KClass<*>, targetField: KParameter, source: DatasetRecord): Any? {
    val structName = targetStruct.simpleName
    val targetName = targetField.name ?: throw IllegalArgumentException("Cannot get a name for some $structName field")
    val sourceValue = source.fields[targetName]
    if (sourceValue == null) {
      if (targetField.isOptional) {
        return null
      }

      val suggested = findSimilar(targetName, source.fields.keys).joinToString(", ") { "'$it'" }
      throw IllegalArgumentException("$structName.$targetName is not in dataset. Maybe: $suggested?")
    }

    val targetType = getTypeName(targetField.type.classifier as KClass<*>)
    val sourceType = sourceValue::class
    if (!isTypeCompatible(sourceValue, targetField.type)) {
      val sourceTypeName = getTypeName(sourceType)
      throw IllegalArgumentException("$structName.$targetName is $sourceTypeName, not $targetType!")
    }

    return sourceValue
  }

}
