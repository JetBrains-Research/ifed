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
)

class JsonExecutionEngine : ExecutionEngine {
  override suspend fun prepare(ctx: PrepareEngineContext) {
    TODO("Not yet implemented")
  }

  override suspend fun aggregate(plan: ByteString, checkpoints: ReceiveChannel<ByteString>): ByteString {
    val agg = Json.decodeFromString<Plan>(plan.decodeToString()).agg
    return if (agg == "sum") {
      checkpoints
        .map { it.decodeToString().toInt() }
        .toList()
        .sum()
        .toString()
        .encodeToByteString()
    } else {
      throw IllegalArgumentException("Only sum aggregation is supported, but got '$agg'")
    }
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) {
    TODO("Not yet implemented")
  }

  override suspend fun createAgentPlan(plan: ByteString, iterationNumber: Long?): ByteString {
    return Json.decodeFromString<Plan>(plan.decodeToString()).client.encodeToByteString()
  }
}
