package org.jetbrains.ifed.engine.kotlin

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.io.bytestring.ByteString
import kotlinx.io.bytestring.decodeToString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.engine.api.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.PrepareEngineContext
import org.jetbrains.ifed.engine.api.ServerEngine
import javax.script.ScriptEngineManager
import kotlin.reflect.full.callSuspend

class KotlinServerEngine : ServerEngine {
  private val engine = ScriptEngineManager().getEngineByExtension("kts")
    ?: throw IllegalStateException("Kotlin script engine not found")

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun prepare(ctx: PrepareEngineContext) {
    val code = ctx.plan.decodeToString().lines().filterNot { it.startsWith("#!") }.joinToString("\n")
    engine.eval(code)
    val prepareFn = engine.eval("::prepare") as kotlin.reflect.KFunction<*>
    val stateArg = prepareFn.parameters.first()
    val stateSerializer = createSerializer<Any>(stateArg.type)
    val serverState = ProtoBuf.decodeFromByteArray(stateSerializer, ctx.serverCheckpointPath.toFile().readBytes())

    val result = if (prepareFn.isSuspend) {
      prepareFn.callSuspend(serverState) ?: throw IllegalStateException("prepare() returned null")
    } else {
      prepareFn.call(serverState) ?: throw IllegalStateException("prepare() returned null")
    }

    // Result should be a Pair: agentState to intermediateState
    val resultPair = result as? Pair<*, *> ?: throw IllegalArgumentException("prepare() must return Pair<AgentState, IntermediateState>")
    val agentState = resultPair.first ?: throw IllegalStateException("Agent state is null")
    val intermediateState = resultPair.second ?: throw IllegalStateException("Intermediate state is null")

    // Determine serializers for return types
    val returnType = prepareFn.returnType
    val agentType = returnType.arguments[0].type ?: throw IllegalArgumentException("Cannot determine agent state type")
    val intermediateType = returnType.arguments[1].type ?: throw IllegalArgumentException("Cannot determine intermediate state type")

    val agentSerializer = createSerializer<Any>(agentType)
    val intermediateSerializer = createSerializer<Any>(intermediateType)

    ctx.outputAgentCheckpointPath.toFile().writeBytes(ProtoBuf.encodeToByteArray(agentSerializer, agentState))
    ctx.outputIntermediateCheckpointPath.toFile().writeBytes(ProtoBuf.encodeToByteArray(intermediateSerializer, intermediateState))
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun aggregate(plan: ByteString, checkpoints: ReceiveChannel<ByteString>): ByteString {
    val code = plan.decodeToString().lines().filterNot { it.startsWith("#!") }.joinToString("\n")
    engine.eval(code)
    val aggregateFn = engine.eval("::aggregate") as kotlin.reflect.KFunction<*>

    // Get the checkpoint type from the function parameter
    val checkpointArg = aggregateFn.parameters.first()
    val checkpointType = checkpointArg.type.arguments.first().type
      ?: throw IllegalArgumentException("Cannot determine checkpoint element type")
    val checkpointSerializer = createSerializer<Any>(checkpointType)

    // Convert channel of ByteStrings to sequence of deserialized objects
    val checkpointSequence = sequence {
      while (true) {
        val byteString = checkpoints.tryReceive().getOrNull() ?: break
        val checkpoint = ProtoBuf.decodeFromByteArray(checkpointSerializer, byteString.toByteArray())
        yield(checkpoint)
      }
    }

    val result = if (aggregateFn.isSuspend) {
      aggregateFn.callSuspend(checkpointSequence) ?: throw IllegalStateException("aggregate() returned null")
    } else {
      aggregateFn.call(checkpointSequence) ?: throw IllegalStateException("aggregate() returned null")
    }

    val resultSerializer = createSerializer<Any>(aggregateFn.returnType)
    return ByteString(ProtoBuf.encodeToByteArray(resultSerializer, result))
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun finalize(ctx: FinalizeEngineContext) {
    val code = ctx.plan.decodeToString().lines().filterNot { it.startsWith("#!") }.joinToString("\n")
    engine.eval(code)
    val finalizeFn = engine.eval("::finalize") as kotlin.reflect.KFunction<*>

    // finalize(aggregatedState, intermediateState) -> serverState
    val aggregatedArg = finalizeFn.parameters[0]
    val intermediateArg = finalizeFn.parameters[1]

    val aggregatedSerializer = createSerializer<Any>(aggregatedArg.type)
    val intermediateSerializer = createSerializer<Any>(intermediateArg.type)

    val aggregatedState = ProtoBuf.decodeFromByteArray(aggregatedSerializer, ctx.aggregatedCheckpointPath.toFile().readBytes())
    val intermediateState = ProtoBuf.decodeFromByteArray(intermediateSerializer, ctx.intermediateCheckpointPath.toFile().readBytes())

    val result = if (finalizeFn.isSuspend) {
      finalizeFn.callSuspend(aggregatedState, intermediateState) ?: throw IllegalStateException("finalize() returned null")
    } else {
      finalizeFn.call(aggregatedState, intermediateState) ?: throw IllegalStateException("finalize() returned null")
    }

    val resultSerializer = createSerializer<Any>(finalizeFn.returnType)
    ctx.outputServerCheckpointPath.toFile().writeBytes(ProtoBuf.encodeToByteArray(resultSerializer, result))
  }

  override suspend fun createAgentPlan(plan: ByteString, iterationNumber: Long?): ByteString {
    // For now, just return the plan as-is
    // This method seems to be a placeholder based on the todo comment in the interface
    return plan
  }
}
