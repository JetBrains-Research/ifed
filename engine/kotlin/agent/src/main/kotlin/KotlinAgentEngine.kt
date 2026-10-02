package org.jetbrains.ifed.engine.kotlin.agent

import org.jetbrains.ifed.dataset.api.DatasetEnumValue

import org.jetbrains.ifed.engine.api.common.*
import kotlinx.coroutines.CancellationException
import org.jetbrains.ifed.engine.api.common.ExecutionStage
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.dataset.common.CompositeDatasetReader
import org.jetbrains.ifed.common.std.ResourceScope
import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.kotlin.common.*
import java.nio.file.Path
import kotlin.reflect.KClass
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.kotlinFunction

class KotlinAgentEngine(private val datasets: DatasetStorageView) : AgentEngine {
  companion object {
    val GENERATOR_LIMIT = System.getenv("IFED_GENERATOR_LIMIT")?.toLongOrNull() ?: 10000L
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun federate(ctx: FederateContext) {
    var lastStage = ExecutionStage.PLAN_LOADING
    fun stage(value: ExecutionStage) { lastStage = value; ExecutionProgress.report(value) }
    stage(ExecutionStage.PLAN_LOADING)
    val planPath = Path.of(ctx.plan)
    val planLoader = ParsedPlan(planPath)
    try {
      val federateFn = planLoader.getFunction("federate")
      val stateArg = federateFn.parameters.first()
      val stateSerializer = createSerializer<Any>(stateArg.type)
      stage(ExecutionStage.STATE_LOADING)
      val state = proto.decodeFromByteArray(stateSerializer, Path.of(ctx.input).toFile().readBytes())
      val builders = planLoader.getBuilders(planPath)
      ResourceScope().use { readers ->
        stage(ExecutionStage.SOURCE_PREPARATION)
        val datasetArgs = mutableListOf<Sequence<Any>>()
        for (datasetArg in federateFn.parameters.drop(1)) {
          val datasetParamName = datasetArg.name ?: throw IllegalArgumentException("Dataset arg has no name")
          val datasetRecordClass = (datasetArg.type.arguments.first().type?.classifier as? KClass<*>)
          val datasetName = datasetRecordClass?.simpleName?.removeSuffix("Record") ?: datasetParamName
          val recordType = datasetArg.type.arguments.first().type
            ?: throw IllegalArgumentException("Cannot determine element type for parameter ${datasetArg.name}")
          val recordClass = recordType.classifier as KClass<*>
          val recordTypeName = getTypeName(recordClass)
          val recordCtor = recordClass.primaryConstructor
            ?: throw IllegalArgumentException("$recordTypeName has no constructor")

          val builderInfo = builders[datasetName]
          if (builderInfo != null) {
            val baseDataset = builderInfo.baseDataset
            val (makeFn, companionInstance) = findMake(recordClass)
              ?: error("$recordTypeName must have a companion object with make() function")
            if (baseDataset != null) {
              val baseVersions = ctx.datasets[baseDataset] ?: error("No versions for base dataset '$baseDataset'")
              val versionReaders = baseVersions.map { version ->
                readers.open { datasets.openToRead(DatasetIdentity(baseDataset, version)) }
              }
              val datasetReader = CompositeDatasetReader(versionReaders)
              // Slice is applied to the base (physical) source — the builder consumes the first N base records.
              val baseSlice = ctx.datasetSlice[baseDataset]
              val baseSeq = datasetReader.iterate()
              val slicedBase = if (baseSlice != null) baseSeq.take(baseSlice) else baseSeq
              val builtRecords = slicedBase.mapNotNull { baseRecord ->
                val input = castArg(makeFn, baseRecord)
                makeFn.call(companionInstance, input)
              }
              datasetArgs.add(builtRecords)
            } else {
              // Generator: run until make() returns null or GENERATOR_LIMIT is reached.
              val limit = GENERATOR_LIMIT.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
              val generated = generateSequence { makeFn.call(companionInstance) }
                .take(limit)
                .toList()
                .asSequence()
              datasetArgs.add(generated)
            }
          } else {
            // Physical dataset (apply slice if set).
            val slice = ctx.datasetSlice[datasetName]
            val versions = ctx.datasets[datasetName]
              ?: error("No versions for dataset '$datasetName' in FederateContext")
            val versionReaders = versions.map { version ->
              readers.open { datasets.openToRead(DatasetIdentity(datasetName, version)) }
            }
            val compositeReader = CompositeDatasetReader(versionReaders)
            val baseSeq = compositeReader.iterate()
            val sliced = if (slice != null) baseSeq.take(slice) else baseSeq
            datasetArgs.add(sliced.map { record ->
              val args = recordCtor.parameters.mapNotNull { param ->
                makeStructField(recordClass, param, record)?.let { param to it }
              }.toMap()
              recordCtor.callBy(args)
            })
          }
        }

        // todo: make dataset traversal lazy
        stage(ExecutionStage.FEDERATION)
        val result = planLoader.federate(state, *datasetArgs.toTypedArray())
          ?: throw IllegalStateException("federate() returned null")
        stage(ExecutionStage.OUTPUT_SERIALIZATION)
        Path.of(ctx.output).toFile().writeBytes(proto.encodeToByteArray(stateSerializer, result))
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      val causes = generateSequence<Throwable>(e) { it.cause }.take(16).toList()
      causes.filterIsInstance<CancellationException>().firstOrNull()?.let { throw it }
      causes.filterIsInstance<OutOfMemoryError>().firstOrNull()?.let { throw it }
      val detail = e.diagnosedFailure()
      val location = planLoader.failureLocation(e)
      val existing = detail?.context
      val context = existing?.copy(location = location ?: existing.location)
        ?: location?.let { FailureContext(it, emptyList()) }
      if (context == null) throw e
      throw ExecutionFailure(detail?.reason ?: if (e is IllegalArgumentException) FailureReason.INVALID_CONFIGURATION else FailureReason.UNKNOWN,
        lastStage, e, context)
    }
  }

  private fun castArg(fn: KFunction<*>, record: DatasetRecord): Any {
    // Skip INSTANCE/EXTENSION_RECEIVER parameters (e.g. companion object receiver)
    val param = fn.parameters.firstOrNull { it.kind == KParameter.Kind.VALUE }
      ?: error("Builder function ${fn.name} has no value parameter")
    val paramClass = param.type.classifier as? KClass<*> ?: error("Cannot determine type of builder parameter")
    if (paramClass == DatasetRecord::class) return record
    val ctor = paramClass.primaryConstructor ?: error("${getTypeName(paramClass)} has no primary constructor")
    val args = ctor.parameters.mapNotNull { p -> makeStructField(paramClass, p, record)?.let { p to it } }.toMap()
    return ctor.callBy(args)
  }

  private fun makeStructField(targetStruct: KClass<*>, targetField: KParameter, source: DatasetRecord): Any? {
    val structName = targetStruct.simpleName
    val targetName = targetField.name ?: throw IllegalArgumentException("Cannot get a name for some $structName field")
    val sourceValue = source.fields[targetName]
    if (sourceValue == null) {
      if (targetField.isOptional) {
        return null
      }

      throw fieldFailure(targetStruct, targetField, null)
    }

    val targetClass = targetField.type.classifier as KClass<*>
    if (sourceValue is DatasetEnumValue) {
      val enumType = targetField.type.classifier as? KClass<*>
      if (enumType?.java?.isEnum == true) return enumType.java.enumConstants.firstOrNull {
        (it as Enum<*>).name == sourceValue.name
      } ?: throw fieldFailure(targetStruct, targetField, sourceValue)
    }
    if (!isTypeCompatible(sourceValue, targetField.type)) {
      throw fieldFailure(targetStruct, targetField, sourceValue)
    }

    val number = numericValue(sourceValue)
    if (number != null && !targetClass.isInstance(sourceValue)) {
      return coerceNumber(number, targetClass)
    }
    return sourceValue
  }

  private fun fieldFailure(type: KClass<*>, field: KParameter, value: Any?): Exception {
    val expected = when (field.type.classifier) {
      Float::class -> DiagnosticType.FLOAT32
      Double::class -> DiagnosticType.FLOAT64
      Int::class -> DiagnosticType.INT32
      Long::class -> DiagnosticType.INT64
      Boolean::class -> DiagnosticType.BOOL
      String::class -> DiagnosticType.STRING
      else -> DiagnosticType.UNKNOWN
    }
    val context = FailureContext(null, listOf(FieldObservation(
      DiagnosticField(DiagnosticSubject.DATASET_FIELD, type.simpleName?.removeSuffix("Record"), field.name.orEmpty()),
      TensorDescription(expected, if (expected == DiagnosticType.UNKNOWN) null else emptyList()), describeDiagnosticValue(value))))
    return if (context.valid()) DatasetFieldFailure(context, ExecutionStage.UNKNOWN, IllegalArgumentException("Invalid dataset field"))
      else IllegalArgumentException("Invalid dataset field")
  }

  private fun findMake(recordClass: KClass<*>): Pair<KFunction<*>, Any>? {
    val companionField = try {
      recordClass.java.getField("Companion")
    } catch (_: NoSuchFieldException) { return null }
    val companionInstance = companionField.get(null) ?: return null
    val javaMethod = companionField.type.declaredMethods.firstOrNull { it.name == "make" } ?: return null
    val makeFn = javaMethod.kotlinFunction ?: return null
    return makeFn to companionInstance
  }
}
