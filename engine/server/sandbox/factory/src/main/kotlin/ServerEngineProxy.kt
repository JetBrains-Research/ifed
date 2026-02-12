package org.jetbrains.ifed.engine.server.sandbox.factory

import WorkerPool
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.server.api.*
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import com.google.protobuf.ByteString as ProtoByteString

class ServerEngineProxy(
  private val engineType: ExecutionEngineType,
  private val workers: WorkerPool
) : ServerEngine {
  @OptIn(ExperimentalSerializationApi::class)
  private suspend inline fun <reified T> execute(commandType: CommandType, payload: T) {
    val serializer = serializer<T>()
    val bytes = ProtoBuf.encodeToByteArray(serializer, payload)
    val request = ExecuteRequest.newBuilder()
      .setEngineType(engineType.name)
      .setCommandType(commandType)
      .setPayload(ProtoByteString.copyFrom(bytes))
      .build()

    // idea: set in request auto-generated source dir OR uses dir after refactoring ctx
    // when worker is selected it moves auto-generated dir to his sandboxed dir
    // results it stores to local folder and sets its path to response
    val response = workers.post(request)
    if (response.error.isNotEmpty()) {
      throw RuntimeException("Sandbox execution failed: ${response.error}")
    }
  }

  // todo: somewhere should be done hardlinks to sandboxed fs and backward
  override suspend fun init(ctx: InitEngineContext) = execute(CommandType.CT_INIT, ctx)
  override suspend fun prepare(ctx: PrepareEngineContext) = execute(CommandType.CT_PREPARE, ctx)
  override suspend fun aggregate(ctx: AggregateEngineContext) = execute(CommandType.CT_AGGREGATE, ctx)
  override suspend fun finalize(ctx: FinalizeEngineContext) = execute(CommandType.CT_FINALIZE, ctx)
  override suspend fun createAgentPlan(ctx: CreateAgentPlanContext) = execute(CommandType.CT_AGENT_PLAN, ctx)
}
