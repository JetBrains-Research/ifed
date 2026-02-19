package org.jetbrains.ifed.engine.sandbox.agent.service

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.kotlin.agent.KotlinAgentEngine
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt

class AgentEngineService(
  private val datasets: DatasetStorage,
) : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() { // todo: reuse factory here
  private val kotlinEngine = KotlinAgentEngine { datasets.openToRead(it).iterate() }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun execute(request: ExecuteRequest): ExecuteResponse {
    return try {
      val engine: AgentEngine = when (ExecutionEngineType.valueOf(request.engineType)) {
        ExecutionEngineType.KOTLIN -> kotlinEngine
        else -> throw IllegalArgumentException("Unknown engine type: ${request.engineType}")
      }

      val payload = request.payload.toByteArray()
      when (request.commandType) {
        CommandType.CT_FEDERATE -> {
          val ctx = decode<FederateContext>(payload)
          engine.federate(ctx)
        }
        else -> throw IllegalArgumentException("Unsupported command type for agent engine: ${request.commandType}")
      }
      ExecuteResponse.getDefaultInstance()
    } catch (e: Exception) {
      ExecuteResponse.newBuilder().setError(e.message ?: e.toString()).build()
    }
  }

  @OptIn(ExperimentalSerializationApi::class)
  private inline fun <reified T> decode(bytes: ByteArray): T =
    ProtoBuf.decodeFromByteArray(serializer<T>(), bytes)
}
