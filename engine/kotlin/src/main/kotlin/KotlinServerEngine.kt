package org.jetbrains.ifed.engine.kotlin

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.engine.api.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.InitEngineContext
import org.jetbrains.ifed.engine.api.PrepareEngineContext
import org.jetbrains.ifed.engine.api.ServerEngine
import kotlin.reflect.KFunction
import kotlin.reflect.KType
import kotlin.reflect.full.callSuspend

class KotlinServerEngine : ServerEngine {
  // todo... test it and use in client
  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun init(ctx: InitEngineContext) {
    val plan = ParsedPlan(ctx.plan)
    val initFn = plan.getFunction("init")
    val serverState = call<Any>(initFn)
    val serverStateBytes = encode(serverState, initFn.returnType)
    ctx.serverStatePath.toFile().writeBytes(serverStateBytes)
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun prepare(ctx: PrepareEngineContext) {
    val plan = ParsedPlan(ctx.plan)
    val prepareFn = plan.getFunction("prepare")
    val serverStateType = prepareFn.parameters[0].type
    val serverState = decode(ctx.serverStatePath.toFile().readBytes(), serverStateType)
    val (agentState, interState) = call<Pair<Any, Any>>(prepareFn, serverState)
    val agentStateBytes = encode(agentState, prepareFn.returnType.arguments[0].type!!)
    val interStateBytes = encode(interState, prepareFn.returnType.arguments[1].type!!)
    ctx.agentStatePath.toFile().writeBytes(agentStateBytes)
    ctx.interStatePath.toFile().writeBytes(interStateBytes)
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun aggregate(planBytes: ByteString, agentStates: ReceiveChannel<ByteString>): ByteString {
    val plan = ParsedPlan(planBytes)
    val aggregateFn = plan.getFunction("aggregate")
    val agentStateType = aggregateFn.parameters[0].type.arguments[0].type!!
    val agentStateSeq = sequence {
      while (true) {
        val bytes = agentStates.tryReceive().getOrNull() ?: break
        val state = decode(bytes.toByteArray(), agentStateType)
        yield(state)
      }
    }

    val aggregatedState = call<Any>(aggregateFn, agentStateSeq)
    return ByteString(encode(aggregatedState, aggregateFn.returnType))
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun finalize(ctx: FinalizeEngineContext) {
    val plan = ParsedPlan(ctx.plan)
    val finalizeFn = plan.getFunction("finalize")
    val aggrState = decode(ctx.aggrStatePath.toFile().readBytes(), finalizeFn.parameters[0].type)
    val interState = decode(ctx.interStatePath.toFile().readBytes(), finalizeFn.parameters[1].type)
    val serverState = call<Any>(finalizeFn, aggrState, interState)
    val serverStateBytes = encode(serverState, finalizeFn.returnType)
    ctx.serverStatePath.toFile().writeBytes(serverStateBytes)
  }

  override suspend fun createAgentPlan(planBytes: ByteString, iterationNumber: Long?): ByteString {
    // For now, just return the plan as-is
    return planBytes
  }

  private suspend inline fun <reified T> call(fn: KFunction<*>, vararg args: Any?): T {
    @Suppress("UNCHECKED_CAST")
    val result = if (fn.isSuspend) fn.callSuspend(*args) else fn.call(*args)
      ?: throw IllegalStateException("${fn.name}() must return non-null")
    return result as? T ?: throw IllegalStateException("${fn.name}() must return ${T::class}")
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
