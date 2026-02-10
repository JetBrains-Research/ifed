package org.jetbrains.ifed.engine.server.kotlin

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.engine.server.api.*
import org.jetbrains.ifed.engine.kotlin.*
import org.slf4j.LoggerFactory
import kotlin.io.path.Path
import kotlin.reflect.KType

class KotlinServerEngine : ServerEngine {
  companion object {
    private val log = LoggerFactory.getLogger(KotlinServerEngine::class.java)
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun init(ctx: InitEngineContext) {
    val plan = ParsedPlan(Path(ctx.planPath))
    val serverState = plan.init()
      ?: throw IllegalStateException("init() must return non-null")
    val initFn = plan.getFunction("init")
    val serverStateBytes = encode(serverState, initFn.returnType)
    Path(ctx.serverStatePath).toFile().writeBytes(serverStateBytes)
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun prepare(ctx: PrepareEngineContext) {
    val plan = ParsedPlan(Path(ctx.planPath))
    val prepareFn = plan.getFunction("prepare")
    val serverStateType = prepareFn.parameters[0].type
    val serverState = decode(Path(ctx.serverStatePath).toFile().readBytes(), serverStateType)
    val (agentState, interState) = plan.prepare(serverState)
    val agentStateType = prepareFn.returnType.arguments[0].type
      ?: throw IllegalStateException("prepare() return type argument 0 has no type")
    val interStateType = prepareFn.returnType.arguments[1].type
      ?: throw IllegalStateException("prepare() return type argument 1 has no type")
    val agentStateBytes = encode(agentState, agentStateType)
    val interStateBytes = encode(interState, interStateType)
    Path(ctx.agentStatePath).toFile().writeBytes(agentStateBytes)
    Path(ctx.interStatePath).toFile().writeBytes(interStateBytes)
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun aggregate(ctx: AggregateEngineContext) {
    val plan = ParsedPlan(Path(ctx.planPath))
    val aggregateFn = plan.getFunction("aggregate")
    val agentStateType = aggregateFn.parameters[0].type.arguments[0].type
      ?: throw IllegalStateException("aggregate() parameter type argument has no type")

    // todo: use Flow instead of sequence
    val agentStateSeq = ctx.agentStatePaths.asSequence().map { pathStr ->
      decode(Path(pathStr).toFile().readBytes(), agentStateType)
    }

    val aggregatedState = plan.aggregate(agentStateSeq)
      ?: throw IllegalStateException("aggregate() must return non-null")
    val aggregatedBytes = encode(aggregatedState, aggregateFn.returnType)
    Path(ctx.aggrStatePath).toFile().writeBytes(aggregatedBytes)
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun finalize(ctx: FinalizeEngineContext) {
    val plan = ParsedPlan(Path(ctx.planPath))
    val finalizeFn = plan.getFunction("finalize")
    val aggrState = decode(Path(ctx.aggrStatePath).toFile().readBytes(), finalizeFn.parameters[0].type)
    val interState = decode(Path(ctx.interStatePath).toFile().readBytes(), finalizeFn.parameters[1].type)
    val serverState = plan.finalize(aggrState, interState)
      ?: throw IllegalStateException("finalize() must return non-null")
    val serverStateBytes = encode(serverState, finalizeFn.returnType)
    Path(ctx.serverStatePath).toFile().writeBytes(serverStateBytes)
  }

  override suspend fun createAgentPlan(ctx: CreateAgentPlanContext) {
    // For now, just copy the plan as-is
    Path(ctx.planPath).toFile().copyTo(Path(ctx.agentPlanPath).toFile(), overwrite = true)
  }

  @OptIn(ExperimentalSerializationApi::class)
  private fun encode(field: Any, type: KType): ByteArray {
    val serializer = createSerializer<Any>(type)
    return ProtoBuf.encodeToByteArray(serializer, field)
  }

  @OptIn(ExperimentalSerializationApi::class)
  private fun decode(bytes: ByteArray, arg: KType): Any {
    val serializer = createSerializer<Any>(arg)
    return ProtoBuf.decodeFromByteArray(serializer, bytes)
  }
}
