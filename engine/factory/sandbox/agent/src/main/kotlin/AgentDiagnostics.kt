package org.jetbrains.ifed.engine.factory.sandbox.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.engine.api.agent.DiagnosticProbe
import org.jetbrains.ifed.engine.api.agent.DiagnoseRequest
import org.jetbrains.ifed.engine.api.agent.DiagnoseResponse
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironment
import org.jetbrains.ifed.engine.sandbox.pool.CommandExecutor
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPool
import org.jetbrains.ifed.sandbox.CommandType
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal class AgentDiagnostics(
  workers: WorkerPool,
  private val probeTimeout: Duration = 120.seconds,
) {
  private val executor = CommandExecutor(workers, ExecutionEngineType.KOTLIN)

  suspend fun run(datasetName: String, datasetVersion: String): DiagnoseResponse = withContext(Dispatchers.Default) {
    val cpu = checkNotNull(withTimeoutOrNull(probeTimeout) { probe(datasetName, datasetVersion, DiagnosticProbe.CPU) }) {
      "CPU diagnostics timed out"
    }
    if (cpu.engines.none { it.engineType == "PYTORCH" && it.available }) return@withContext cpu.copy(gpuAvailable = false)
    val gpu = try {
      withTimeoutOrNull(probeTimeout) { probe(datasetName, datasetVersion, DiagnosticProbe.GPU) }
        ?: DiagnoseResponse(gpuAvailable = false, gpuError = "GPU diagnostic timed out.")
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      DiagnoseResponse(gpuAvailable = false, gpuError = "GPU diagnostic failed.")
    }
    val available = gpu.gpuAvailable == true && gpu.gpuDevice in setOf("cuda", "mps")
    cpu.copy(
      gpuAvailable = available,
      gpuDevice = if (available) gpu.gpuDevice else null,
      gpuName = if (available) gpu.gpuName else null,
      gpuError = gpu.gpuError,
    )
  }

  @OptIn(ExperimentalSerializationApi::class)
  private suspend fun probe(datasetName: String, datasetVersion: String, probe: DiagnosticProbe): DiagnoseResponse {
    // Distinct affinities force a fresh process before touching GPU runtime state.
    val bytes = executor.runWithResponse(CommandType.CT_DIAGNOSE, NoopTaskEnvironment, affinityKey = "diagnostic/$probe") {
      DiagnoseRequest(datasetName, datasetVersion, probe)
    }
    require(bytes.isNotEmpty()) { "Diagnostic response is empty" }
    return ProtoBuf.decodeFromByteArray(serializer<DiagnoseResponse>(), bytes)
  }
}
