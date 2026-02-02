package org.jetbrains.ifed.engine.kotlin

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.engine.api.AggregateEngineContext
import org.jetbrains.ifed.engine.api.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.InitEngineContext
import org.jetbrains.ifed.engine.api.PrepareEngineContext
import org.jetbrains.ifed.engine.api.ServerEngine
import org.slf4j.LoggerFactory
import java.io.InputStream
import kotlin.reflect.KType

class KotlinServerEngine : ServerEngine {
  companion object {
    private val log = LoggerFactory.getLogger(KotlinServerEngine::class.java)
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun init(ctx: InitEngineContext) {
    val plan = ParsedPlan(ctx.plan)
    val serverState = plan.init()
      ?: throw IllegalStateException("init() must return non-null")
    val initFn = plan.getFunction("init")
    val serverStateBytes = encode(serverState, initFn.returnType)
    ctx.serverStatePath.toFile().writeBytes(serverStateBytes)
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun prepare(ctx: PrepareEngineContext) {
    val plan = ParsedPlan(ctx.plan)
    val prepareFn = plan.getFunction("prepare")
    val serverStateType = prepareFn.parameters[0].type
    val serverState = decode(ctx.serverStatePath.toFile().readBytes(), serverStateType)
    val (agentState, interState) = plan.prepare(serverState)
    val agentStateType = prepareFn.returnType.arguments[0].type
      ?: throw IllegalStateException("prepare() return type argument 0 has no type")
    val interStateType = prepareFn.returnType.arguments[1].type
      ?: throw IllegalStateException("prepare() return type argument 1 has no type")
    val agentStateBytes = encode(agentState, agentStateType)
    val interStateBytes = encode(interState, interStateType)
    ctx.agentStatePath.toFile().writeBytes(agentStateBytes)
    ctx.interStatePath.toFile().writeBytes(interStateBytes)
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun aggregate(ctx: AggregateEngineContext) {
    val plan = ParsedPlan(ctx.plan)
    val aggregateFn = plan.getFunction("aggregate")
    val agentStateType = aggregateFn.parameters[0].type.arguments[0].type
      ?: throw IllegalStateException("aggregate() parameter type argument has no type")

    // todo: use Flow instead of sequence
    val agentStateSeq = ctx.agentStatePaths.asSequence().map { path ->
      decode(path.toFile().readBytes(), agentStateType)
    }

    val aggregatedState = plan.aggregate(agentStateSeq)
      ?: throw IllegalStateException("aggregate() must return non-null")
    val aggregatedBytes = encode(aggregatedState, aggregateFn.returnType)
    ctx.aggrStatePath.toFile().writeBytes(aggregatedBytes)
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun finalize(ctx: FinalizeEngineContext) {
    val plan = ParsedPlan(ctx.plan)
    val finalizeFn = plan.getFunction("finalize")
    val aggrState = decode(ctx.aggrStatePath.toFile().readBytes(), finalizeFn.parameters[0].type)
    val interState = decode(ctx.interStatePath.toFile().readBytes(), finalizeFn.parameters[1].type)
    val serverState = plan.finalize(aggrState, interState)
      ?: throw IllegalStateException("finalize() must return non-null")
    val serverStateBytes = encode(serverState, finalizeFn.returnType)
    ctx.serverStatePath.toFile().writeBytes(serverStateBytes)
  }

  override suspend fun createAgentPlan(planBytes: InputStream, iterationNumber: Long?): InputStream {
    // For now, just return the plan as-is (read bytes to allow closing the original stream)
    return planBytes.readBytes().inputStream()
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
