package org.jetbrains.ifed.engine.sandbox.server.service

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.kotlin.server.KotlinServerEngine
import org.jetbrains.ifed.engine.pytorch.server.PytorchServerBridge
import org.jetbrains.ifed.engine.pytorch.server.PytorchServerEngine
import org.jetbrains.ifed.engine.sandbox.worker.AbstractEngineService
import java.nio.file.Path
import kotlin.io.path.isDirectory
import org.jetbrains.ifed.engine.tff.server.TffServerEngine
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest

class ServerEngineService(tffBatchSize: Int, private val pytorchVenvPath: Path? = null) : AbstractEngineService() {
  private val kotlinEngine = KotlinServerEngine()
  private val tffEngine = TffServerEngine(tffBatchSize)
  private var pytorchEngine: PytorchServerEngine? = null

  suspend fun start() {
    if (pytorchVenvPath != null && pytorchVenvPath.isDirectory()) {
      PytorchServerBridge.setup()
      pytorchEngine = PytorchServerEngine(pytorchVenvPath)
    }
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun handle(request: ExecuteRequest): ByteArray {
    val engine = when (ExecutionEngineType.valueOf(request.engineType)) {
      ExecutionEngineType.KOTLIN -> kotlinEngine
      ExecutionEngineType.TFF -> tffEngine
      ExecutionEngineType.PYTORCH -> pytorchEngine ?: throw IllegalStateException("PyTorch engine not available: venv path not configured")
      else -> throw IllegalArgumentException("Unknown engine type: ${request.engineType}")
    }

    val payload = request.payload.toByteArray()
    when (request.commandType) {
      CommandType.CT_INIT -> engine.init(decode(payload))
      CommandType.CT_PREPARE -> engine.prepare(decode(payload))
      CommandType.CT_AGGREGATE -> engine.aggregate(decode(payload))
      CommandType.CT_FINALIZE -> engine.finalize(decode(payload))
      CommandType.CT_FEDERATE -> throw IllegalArgumentException("Federate is not supported on server engine")
      else -> throw IllegalArgumentException("Unknown command type: ${request.commandType}")
    }
    return byteArrayOf()
  }

  @OptIn(ExperimentalSerializationApi::class)
  private inline fun <reified T> decode(bytes: ByteArray): T =
    ProtoBuf.decodeFromByteArray(serializer<T>(), bytes)
}
