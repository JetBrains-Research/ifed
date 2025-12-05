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
import kotlin.reflect.KType
import kotlin.reflect.full.primaryConstructor

private fun isTypeCompatible(value: Any?, expectedType: KType): Boolean {
  if (value == null) {
    return expectedType.isMarkedNullable
  }

  val expectedClassifier = expectedType.classifier as? KClass<*> ?: return false

  // todo: do it without throwing
  return try {
    expectedClassifier.isInstance(value)
  } catch (_: Exception) {
    false
  }
}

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
    val datasetArgs = federateFn.parameters.drop(1).map { datasetArg ->
      val argName = datasetArg.name ?: throw IllegalArgumentException("Data parameter must have a name")
      val dataset = ctx.datasets[argName] ?: throw IllegalArgumentException("Dataset '$argName' not found")
      val recordType = datasetArg.type.arguments.first().type
        ?: throw IllegalArgumentException("Cannot determine element type for parameter ${datasetArg.name}")

      val recordClass = recordType.classifier as KClass<*>
      val constructor = recordClass.primaryConstructor
        ?: throw IllegalArgumentException("Record type must have a primary constructor")

      dataset.map { record ->
        val args = constructor.parameters.associateWith { makeStructField(recordClass, it, record) }
        try {
          constructor.callBy(args)
        } catch (e: IllegalArgumentException) {
          if (e.message?.contains("argument type mismatch") == true) {
            val paramInfo = constructor.parameters.joinToString(", ") { p ->
              "${p.name}: ${p.type}"
            }
            throw IllegalArgumentException(
              "Type mismatch when creating ${recordClass.simpleName}. " +
                "Expected parameters: ($paramInfo). " +
                "Provided values: ${args.map { "${it.key.name}=${it.value}::${it.value?.javaClass?.simpleName}" }}",
              e
            )
          }
          throw e
        }
      }
    }

    val result = federateFn.call(state, *datasetArgs.toTypedArray())
      ?: throw IllegalStateException("federate() returned null")
    ctx.output.toFile().writeBytes(ProtoBuf.encodeToByteArray(stateSerializer, result))
  }

  private fun makeStructField(targetStruct: KClass<*>, targetField: KParameter, source: DatasetRecord): Any {
    val structName = targetStruct.simpleName
    val targetName = targetField.name ?: throw IllegalArgumentException("Cannot get a name for some $structName field")
    // todo: provide alternatives
    val sourceValue = source.fields[targetName] ?: throw IllegalArgumentException("No '$targetName' in dataset record")
    val targetType = getTypeName(targetField.type.classifier as KClass<*>)
    val sourceType = sourceValue::class
    if (!isTypeCompatible(sourceValue, targetField.type)) {
      val sourceTypeName = getTypeName(sourceType)
      throw IllegalArgumentException("$structName.$targetName is $sourceTypeName, not $targetType!")
    }

    return sourceValue
  }

  private fun getTypeName(type: KClass<*>) = type.simpleName ?: type.qualifiedName ?: type.toString()
}
