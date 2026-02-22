package org.jetbrains.ifed.engine.sandbox.server.service

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.kotlin.server.KotlinServerEngine
import org.jetbrains.ifed.engine.sandbox.worker.AbstractEngineService
import org.jetbrains.ifed.engine.tff.server.TffServerEngine
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest

class ServerEngineService(tffBatchSize: Int) : AbstractEngineService() {
  private val kotlinEngine = KotlinServerEngine()
  private val tffEngine = TffServerEngine(tffBatchSize)

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun handle(request: ExecuteRequest) {
    val engine = when (ExecutionEngineType.valueOf(request.engineType)) {
      ExecutionEngineType.KOTLIN -> kotlinEngine
      ExecutionEngineType.TFF -> tffEngine
      else -> throw IllegalArgumentException("Unknown engine type: ${request.engineType}")
    }

    val payload = request.payload.toByteArray()
    when (request.commandType) {
      CommandType.CT_INIT -> engine.init(decode(payload))
      CommandType.CT_PREPARE -> engine.prepare(decode(payload))
      CommandType.CT_AGGREGATE -> engine.aggregate(decode(payload))
      CommandType.CT_FINALIZE -> engine.finalize(decode(payload))
      CommandType.CT_AGENT_PLAN -> engine.createAgentPlan(decode(payload))
      CommandType.CT_FEDERATE -> throw IllegalArgumentException("Federate is not supported on server engine")
      else -> throw IllegalArgumentException("Unknown command type: ${request.commandType}")
    }
  }

  @OptIn(ExperimentalSerializationApi::class)
  private inline fun <reified T> decode(bytes: ByteArray): T =
    ProtoBuf.decodeFromByteArray(serializer<T>(), bytes)
}
