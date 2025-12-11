package org.jetbrains.ifed.engine.json

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.toList
import kotlinx.io.bytestring.ByteString
import kotlinx.io.bytestring.decodeToString
import kotlinx.io.bytestring.encodeToByteString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.ifed.common.std.map
import org.jetbrains.ifed.engine.api.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.InitEngineContext
import org.jetbrains.ifed.engine.api.PrepareEngineContext
import org.jetbrains.ifed.engine.api.ServerEngine

@Serializable
private data class Plan(
  val agg: String = "",
  val client: String = "",
  val prepare: String = "",
  val finalize: String = "",
)

class JsonServerEngine : ServerEngine {
  override suspend fun init(ctx: InitEngineContext) {
    ctx.serverStatePath.toFile().writeText("0")
  }

  override suspend fun prepare(ctx: PrepareEngineContext) {
    val op = Json.decodeFromString<Plan>(ctx.plan.decodeToString()).prepare
    val num = ctx.serverStatePath.toFile().readText().toInt()
    return if (op == "square") {
      ctx.agentStatePath.toFile().writeText((num * num).toString())
      ctx.interStatePath.toFile().writeText((num * num).toString())
    } else {
      throw IllegalArgumentException("Only sum operation is supported, but got '$op'")
    }
  }

  override suspend fun aggregate(planBytes: ByteString, agentStates: ReceiveChannel<ByteString>): ByteString {
    val op = Json.decodeFromString<Plan>(planBytes.decodeToString()).agg
    return if (op == "sum") {
      agentStates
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
    val aggNum = ctx.aggrStatePath.toFile().readText().toInt()
    val intNum = ctx.interStatePath.toFile().readText().toInt()
    return if (op == "sum") {
      ctx.serverStatePath.toFile().writeText((aggNum + intNum).toString())
    } else {
      throw IllegalArgumentException("Only sum operation is supported, but got '$op'")
    }
  }

  override suspend fun createAgentPlan(planBytes: ByteString, iterationNumber: Long?): ByteString {
    return Json.decodeFromString<Plan>(planBytes.decodeToString()).client.encodeToByteString()
  }
}
