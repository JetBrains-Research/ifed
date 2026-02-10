package org.jetbrains.ifed.engine.server.sandbox.factory

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.server.api.*
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import com.google.protobuf.ByteString as ProtoByteString

class ServerEngineProxy(private val engineType: ExecutionEngineType) : ServerEngine {

  @OptIn(ExperimentalSerializationApi::class)
  private inline fun <reified T> buildRequest(commandType: CommandType, payload: T): ExecuteRequest {
    val serializer = serializer<T>()
    val bytes = ProtoBuf.encodeToByteArray(serializer, payload)
    return ExecuteRequest.newBuilder()
      .setEngineType(engineType.name)
      .setCommandType(commandType)
      .setPayload(ProtoByteString.copyFrom(bytes))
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
    val request = buildRequest(CommandType.CT_INIT, ctx)
    val response = execute(request)
    checkResponse(response)
  }

  override suspend fun prepare(ctx: PrepareEngineContext) {
    val request = buildRequest(CommandType.CT_PREPARE, ctx)
    val response = execute(request)
    checkResponse(response)
  }

  override suspend fun aggregate(ctx: AggregateEngineContext) {
    val request = buildRequest(CommandType.CT_AGGREGATE, ctx)
    val response = execute(request)
    checkResponse(response)
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) {
    val request = buildRequest(CommandType.CT_FINALIZE, ctx)
    val response = execute(request)
    checkResponse(response)
  }

  override suspend fun createAgentPlan(ctx: CreateAgentPlanContext) {
    val request = buildRequest(CommandType.CT_AGENT_PLAN, ctx)
    val response = execute(request)
    checkResponse(response)
  }
}
