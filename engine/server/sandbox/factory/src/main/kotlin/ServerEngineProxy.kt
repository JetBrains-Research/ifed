package org.jetbrains.ifed.engine.server.sandbox.factory

import com.google.protobuf.ByteString as ProtoByteString
import kotlinx.io.bytestring.ByteString as KotlinxByteString
import kotlinx.serialization.Serializable
import org.jetbrains.ifed.common.serialize.fromProto
import org.jetbrains.ifed.common.serialize.toProto
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.server.api.*
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import java.io.InputStream

@Serializable
data class InitPayload(
  val plan: ByteArray,
  val serverStatePath: String,
)

@Serializable
data class PreparePayload(
  val plan: ByteArray,
  val serverStatePath: String,
  val agentStatePath: String,
  val interStatePath: String,
)

@Serializable
data class AggregatePayload(
  val plan: ByteArray,
  val agentStatePaths: List<String>,
  val aggrStatePath: String,
)

@Serializable
data class FinalizePayload(
  val plan: ByteArray,
  val aggrStatePath: String,
  val interStatePath: String,
  val serverStatePath: String,
)

@Serializable
data class AgentPlanPayload(
  val plan: ByteArray,
  val iterationNumber: Long?,
)

@Serializable
data class AgentPlanResponsePayload(
  val planBytes: ByteArray,
)

class ServerEngineProxy(private val engineType: ExecutionEngineType) : ServerEngine {

  private fun buildRequest(commandType: CommandType, payload: Any): ExecuteRequest {
    val payloadBytes = when (payload) {
      is InitPayload -> payload.toProto()
      is PreparePayload -> payload.toProto()
      is AggregatePayload -> payload.toProto()
      is FinalizePayload -> payload.toProto()
      is AgentPlanPayload -> payload.toProto()
      else -> throw IllegalArgumentException("Unknown payload type: ${payload::class}")
    }

    return ExecuteRequest.newBuilder()
      .setEngineType(engineType.name)
      .setCommandType(commandType)
      .setPayload(ProtoByteString.copyFrom(payloadBytes.toByteArray()))
      .build()
  }

  private fun checkResponse(response: ExecuteResponse) {
    if (response.error.isNotEmpty()) {
      throw RuntimeException("Sandbox execution failed: ${response.error}")
    }
  }

  private suspend fun execute(request: ExecuteRequest): ExecuteResponse {
    throw UnsupportedOperationException("ServerEngineProxy.execute not implemented")
  }

  override suspend fun init(ctx: InitEngineContext) {
    val payload = InitPayload(
      plan = ctx.plan.readBytes(),
      serverStatePath = ctx.serverStatePath.toString(),
    )
    val request = buildRequest(CommandType.CT_INIT, payload)
    val response = execute(request)
    checkResponse(response)
  }

  override suspend fun prepare(ctx: PrepareEngineContext) {
    val payload = PreparePayload(
      plan = ctx.plan.readBytes(),
      serverStatePath = ctx.serverStatePath.toString(),
      agentStatePath = ctx.agentStatePath.toString(),
      interStatePath = ctx.interStatePath.toString(),
    )
    val request = buildRequest(CommandType.CT_PREPARE, payload)
    val response = execute(request)
    checkResponse(response)
  }

  override suspend fun aggregate(ctx: AggregateEngineContext) {
    val payload = AggregatePayload(
      plan = ctx.plan.readBytes(),
      agentStatePaths = ctx.agentStatePaths.map { it.toString() },
      aggrStatePath = ctx.aggrStatePath.toString(),
    )
    val request = buildRequest(CommandType.CT_AGGREGATE, payload)
    val response = execute(request)
    checkResponse(response)
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) {
    val payload = FinalizePayload(
      plan = ctx.plan.readBytes(),
      aggrStatePath = ctx.aggrStatePath.toString(),
      interStatePath = ctx.interStatePath.toString(),
      serverStatePath = ctx.serverStatePath.toString(),
    )
    val request = buildRequest(CommandType.CT_FINALIZE, payload)
    val response = execute(request)
    checkResponse(response)
  }

  override suspend fun createAgentPlan(planBytes: InputStream, iterationNumber: Long?): InputStream {
    val payload = AgentPlanPayload(
      plan = planBytes.readBytes(),
      iterationNumber = iterationNumber,
    )
    val request = buildRequest(CommandType.CT_AGENT_PLAN, payload)
    val response = execute(request)
    checkResponse(response)

    val responsePayload = fromProto<AgentPlanResponsePayload>(
      KotlinxByteString(response.payload.toByteArray())
    )
    return responsePayload.planBytes.inputStream()
  }
}
