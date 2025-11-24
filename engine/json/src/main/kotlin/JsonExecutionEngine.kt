package org.jetbrains.ifed.engine.json

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.toList
import kotlinx.io.bytestring.ByteString
import kotlinx.io.bytestring.decodeToString
import kotlinx.io.bytestring.encodeToByteString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.ifed.common.std.map
import org.jetbrains.ifed.engine.api.ExecutionEngine
import org.jetbrains.ifed.engine.api.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.PrepareEngineContext

@Serializable
private data class Plan(
  val agg: String = "",
  val client: String = "",
  val prepare: String = "",
  val finalize: String = "",
)

class JsonExecutionEngine : ExecutionEngine {
  override suspend fun prepare(ctx: PrepareEngineContext) {
    val op = Json.decodeFromString<Plan>(ctx.plan.decodeToString()).prepare
    val num = ctx.serverCheckpointPath.toFile().readText().toInt()
    return if (op == "square") {
      ctx.outputAgentCheckpointPath.toFile().writeText((num * num).toString())
      ctx.outputIntermediateCheckpointPath.toFile().writeText((num * num).toString())
    } else {
      throw IllegalArgumentException("Only sum operation is supported, but got '$op'")
    }
  }

  override suspend fun aggregate(plan: ByteString, checkpoints: ReceiveChannel<ByteString>): ByteString {
    val op = Json.decodeFromString<Plan>(plan.decodeToString()).agg
    return if (op == "sum") {
      checkpoints
        .map { it.decodeToString().toInt() }
        .toList()
        .sum()
        .toString()
        .encodeToByteString()
    } else {
      throw IllegalArgumentException("Only sum operation is supported, but got '$op'")
    }
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) {
    val op = Json.decodeFromString<Plan>(ctx.plan.decodeToString()).finalize
    val aggNum = ctx.aggregatedCheckpointPath.toFile().readText().toInt()
    val intNum = ctx.intermediateCheckpointPath.toFile().readText().toInt()
    return if (op == "sum") {
      ctx.outputServerCheckpointPath.toFile().writeText((aggNum + intNum).toString())
    } else {
      throw IllegalArgumentException("Only sum operation is supported, but got '$op'")
    }
  }

  override suspend fun createAgentPlan(plan: ByteString, iterationNumber: Long?): ByteString {
    return Json.decodeFromString<Plan>(plan.decodeToString()).client.encodeToByteString()
  }
}
