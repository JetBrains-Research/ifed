package org.jetbrains.ifed.engine.kotlin.agent

import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.engine.kotlin.common.proto
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.kotlin.common.*
import java.nio.file.Path
import kotlin.reflect.KClass
import kotlin.reflect.KParameter
import kotlin.reflect.full.primaryConstructor

class KotlinAgentEngine(private val datasets: DatasetStorageView) : AgentEngine {
  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun federate(ctx: FederateContext) {
    val planLoader = ParsedPlan(Path.of(ctx.plan))
    val federateFn = planLoader.getFunction("federate")
    val stateArg = federateFn.parameters.first()
    val stateSerializer = createSerializer<Any>(stateArg.type)
    val state = proto.decodeFromByteArray(stateSerializer, Path.of(ctx.input).toFile().readBytes())
    val datasetArgs = mutableListOf<Sequence<Any>>()
    for (datasetArg in federateFn.parameters.drop(1)) {
      val datasetName = datasetArg.name ?: throw IllegalArgumentException("Dataset arg has no name")
      val versions = ctx.datasetVersions[datasetName]
        ?: error("No versions for dataset '$datasetName' in FederateContext")
      val recordType = datasetArg.type.arguments.first().type
        ?: throw IllegalArgumentException("Cannot determine element type for parameter ${datasetArg.name}")

      val recordClass = recordType.classifier as KClass<*>
      val recordTypeName = getTypeName(recordClass)
      val recordCtor =
        recordClass.primaryConstructor ?: throw IllegalArgumentException("$recordTypeName has no constructor")

      val perVersion = mutableListOf<Sequence<DatasetRecord>>()
      for (version in versions) {
        val dataset = datasets.openToRead(DatasetIdentity(datasetName, version))
        perVersion.add(dataset.iterate())
      }
      datasetArgs.add(perVersion.asSequence().flatMap { records ->
        records.map { record ->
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
      })
    }

    // todo: make dataset traversal lazy
    val result = planLoader.federate(state, *datasetArgs.toTypedArray())
      ?: throw IllegalStateException("federate() returned null")
    Path.of(ctx.output).toFile().writeBytes(proto.encodeToByteArray(stateSerializer, result))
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

    val targetClass = targetField.type.classifier as KClass<*>
    val targetType = getTypeName(targetClass)
    val sourceType = sourceValue::class
    if (!isTypeCompatible(sourceValue, targetField.type)) {
      val sourceTypeName = getTypeName(sourceType)
      throw IllegalArgumentException("$structName.$targetName is $sourceTypeName, not $targetType!")
    }

    if (sourceValue is Number && !targetClass.isInstance(sourceValue)) {
      return coerceNumber(sourceValue, targetClass)
    }
    return sourceValue
  }
}
