package org.jetbrains.ifed.engine.kotlin

import kotlinx.io.bytestring.decodeToString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.apache.commons.text.similarity.LevenshteinDistance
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

    // If field is missing
    if (sourceValue == null) {
      // Allow missing field if parameter has a default value
      if (targetField.isOptional) {
        return null
      }
      // Otherwise throw error with suggestions
      throw IllegalArgumentException(
        "$structName.$targetName is not in dataset. Maybe: ${fieldSuggestions(targetName, source)}?"
      )
    }

    val targetType = getTypeName(targetField.type.classifier as KClass<*>)
    val sourceType = sourceValue::class
    if (!isTypeCompatible(sourceValue, targetField.type)) {
      val sourceTypeName = getTypeName(sourceType)
      throw IllegalArgumentException("$structName.$targetName is $sourceTypeName, not $targetType!")
    }

    return sourceValue
  }

  private fun getTypeName(type: KClass<*>) = type.simpleName ?: type.qualifiedName ?: type.toString()

  private fun fieldSuggestions(targetName: String, source: DatasetRecord): String {
    val availableFields = source.fields.keys
    val suggestions = findSimilarNames(targetName, availableFields)
    return suggestions.joinToString(", ") { "'$it'" }
  }

  private fun findSimilarNames(
    targetName: String,
    availableNames: Collection<String>,
    maxSuggestions: Int = 3
  ): List<String> {
    if (availableNames.isEmpty()) return emptyList()

    val levenshtein = LevenshteinDistance()

    return availableNames
      .asSequence()
      .map { name ->
        val distance = levenshtein.apply(targetName.lowercase(), name.lowercase())
        val maxLen = maxOf(targetName.length, name.length)
        val similarity = 1.0 - (distance.toDouble() / maxLen)
        name to similarity
      }
      .filter { it.second > 0.3 } // Only suggest names with >30% similarity
      .sortedByDescending { it.second }
      .take(maxSuggestions)
      .map { it.first }
      .toList()
  }
}
