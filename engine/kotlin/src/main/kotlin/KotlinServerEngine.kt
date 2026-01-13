package org.jetbrains.ifed.engine.kotlin

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.toList
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.engine.api.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.InitEngineContext
import org.jetbrains.ifed.engine.api.PrepareEngineContext
import org.jetbrains.ifed.engine.api.ServerEngine
import org.slf4j.LoggerFactory
import kotlin.reflect.KFunction
import kotlin.reflect.KType
import kotlin.reflect.full.callSuspend

class KotlinServerEngine : ServerEngine {
  companion object {
    private val log = LoggerFactory.getLogger(KotlinServerEngine::class.java)

    // ANSI color codes
    private const val YELLOW = "\u001B[33m"
    private const val RESET = "\u001B[0m"
  }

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
    // todo: use Flow instead of sequence
    val bytesList = agentStates.toList()
    val agentStateSeq = bytesList.asSequence().map { bytes ->
      decode(bytes.toByteArray(), agentStateType)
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
    val originalOut = System.out
    val capturedOut = java.io.ByteArrayOutputStream()
    val printStream = java.io.PrintStream(capturedOut, true)
    try {
      System.setOut(printStream)
      @Suppress("UNCHECKED_CAST")
      val result = if (fn.isSuspend) fn.callSuspend(*args) else fn.call(*args)
        ?: throw IllegalStateException("${fn.name}() must return non-null")

      System.out.flush()
      printStream.flush()
      capturedOut.toString()
        .trim()
        .split('\n')
        .filter { it.isNotBlank() }
        .forEach {
          originalOut.println("${YELLOW}PRINT [${fn.name}]: $it$RESET")
        }
      return result as? T ?: throw IllegalStateException("${fn.name}() must return ${T::class}")
    } finally {
      System.setOut(originalOut)
    }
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
