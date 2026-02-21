package org.jetbrains.ifed.engine.sandbox.agent.service

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.factory.inproc.agent.InprocAgentEngineFactory
import org.jetbrains.ifed.engine.sandbox.common.extractErrorMessage
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt

class AgentEngineService(datasets: DatasetStorageView) : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
  private val engines = InprocAgentEngineFactory(datasets)

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun execute(request: ExecuteRequest): ExecuteResponse = try {
    val engine = engines.create(ExecutionEngineType.valueOf(request.engineType))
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
    val message = extractErrorMessage(e)
    ExecuteResponse.newBuilder().setError(message).build()
  }

  @OptIn(ExperimentalSerializationApi::class)
  private inline fun <reified T> decode(bytes: ByteArray): T =
    ProtoBuf.decodeFromByteArray(serializer<T>(), bytes)
}
