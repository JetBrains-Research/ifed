package org.jetbrains.ifed.engine.sandbox.agent.service

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.factory.inproc.agent.InprocAgentEngineFactory
import org.jetbrains.ifed.engine.sandbox.worker.AbstractEngineService
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import java.nio.file.Path

class AgentEngineService(datasets: DatasetStorageView, shareDir: Path) : AbstractEngineService() {
  private val engines = InprocAgentEngineFactory(datasets, shareDir)
  private var started = false

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun handle(request: ExecuteRequest) {
    if (!started) { engines.start(); started = true }
    val engine = engines.create(ExecutionEngineType.valueOf(request.engineType))
    val payload = request.payload.toByteArray()
    when (request.commandType) {
      CommandType.CT_FEDERATE -> {
        val ctx = decode<FederateContext>(payload)
        engine.federate(ctx)
      }

      else -> throw IllegalArgumentException("Unsupported command type for agent engine: ${request.commandType}")
    }
  }

  @OptIn(ExperimentalSerializationApi::class)
  private inline fun <reified T> decode(bytes: ByteArray): T =
    ProtoBuf.decodeFromByteArray(serializer<T>(), bytes)
}
