package org.jetbrains.ifed.engine.sandbox.agent.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.*
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.factory.inproc.agent.InprocAgentEngineFactory
import org.jetbrains.ifed.engine.sandbox.worker.AbstractEngineService
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

class AgentEngineService(
  datasets: DatasetStorageView,
  depsDir: Path,
) : AbstractEngineService() {
  companion object {
    private val log = LoggerFactory.getLogger(AgentEngineService::class.java)
    private val DIAGNOSE_ENGINES = listOf(ExecutionEngineType.KOTLIN, ExecutionEngineType.PYTORCH)
  }

  private val bridgeDir = depsDir.resolve("pytorch-agent-bridge")
  private val engines = InprocAgentEngineFactory(datasets, bridgeDir)
  private val startMutex = Mutex()
  private var started = false

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun handle(request: ExecuteRequest): ByteArray {
    startMutex.withLock {
      if (!started) { engines.start(); started = true }
    }
    val payload = request.payload.toByteArray()
    return when (request.commandType) {
      CommandType.CT_FEDERATE -> {
        val engine = engines.create(ExecutionEngineType.valueOf(request.engineType))
        val ctx = decode<FederateContext>(payload)
        engine.federate(ctx)
        byteArrayOf()
      }

      CommandType.CT_DIAGNOSE -> {
        val diagnoseRequest = decode<DiagnoseRequest>(payload)
        encode(diagnose(diagnoseRequest))
      }

      else -> throw IllegalArgumentException("Unsupported command type for agent engine: ${request.commandType}")
    }
  }

  private suspend fun diagnose(request: DiagnoseRequest): DiagnoseResponse {
    val diagDataset = mapOf(request.datasetName to listOf(request.datasetVersion))
    val results = DIAGNOSE_ENGINES.map { type ->
      try {
        val engine = engines.create(type)
        smokeTest(engine, type, diagDataset)
        DiagnoseResult(engineType = type.name, available = true)
      } catch (e: Exception) {
        log.debug("Engine {} not available: {}", type, e.message)
        DiagnoseResult(engineType = type.name, available = false, error = e.message)
      }
    }

    log.info("Engine diagnostics: {}", results.joinToString { "${it.engineType}=${it.available}" })

    val gpuResult = detectGpu(diagDataset)

    val sandboxHeapMb = (Runtime.getRuntime().maxMemory() / (1024 * 1024)).toInt()
    return DiagnoseResponse(
      engines = results,
      sandboxHeapMb = sandboxHeapMb,
      sandboxMemoryLimitMb = System.getProperty("ifed.worker.memoryLimitMb")?.toIntOrNull(),
      sandboxDirectMemoryMb = System.getProperty("ifed.worker.directMemoryLimitMb")?.toIntOrNull(),
      sandboxMaterializationMb = System.getProperty("ifed.worker.materializationLimitBytes")?.toLongOrNull()?.div(1024 * 1024)?.toInt(),
      sandboxMemoryLimitEnforced = System.getProperty("ifed.worker.memoryLimitEnforced")?.toBooleanStrictOrNull(),
      gpuAvailable = gpuResult.available,
      gpuName = gpuResult.name,
      gpuDevice = gpuResult.device,
    )
  }

  private data class GpuDetectionResult(val available: Boolean, val name: String?, val device: String?)

  private suspend fun detectGpu(datasets: Map<String, List<String>>): GpuDetectionResult {
    val bridge = engines.pytorchBridge
    if (bridge == null) {
      log.debug("PyTorch bridge not available, skipping GPU detection")
      return GpuDetectionResult(false, null, null)
    }
    val gpuAvail = bridge.isGpuAvailable()
    val deviceName = if (gpuAvail) bridge.gpuDeviceName().ifBlank { null } else null
    val device = bridge.detectDevice()
    log.info("GPU detection: available={}, device={}, name={}", gpuAvail, device, deviceName)

    if (gpuAvail) {
      try {
        val engine = engines.create(ExecutionEngineType.PYTORCH)
        pytorchSmokeTest(engine, datasets)
        log.info("GPU smoke test passed: PyTorch training on {} works", device)
      } catch (e: Exception) {
        log.warn("GPU smoke test failed on {}, marking GPU as unavailable: {}", device, e.message)
        return GpuDetectionResult(false, null, null)
      }
    }

    return GpuDetectionResult(gpuAvail, deviceName, if (gpuAvail) device else null)
  }

  private suspend fun smokeTest(engine: AgentEngine, type: ExecutionEngineType, datasets: Map<String, List<String>>) {
    when (type) {
      ExecutionEngineType.KOTLIN -> kotlinSmokeTest(engine, datasets)
      ExecutionEngineType.PYTORCH -> pytorchSmokeTest(engine, datasets)
      else -> throw IllegalArgumentException("No smoke test for engine type: $type")
    }
  }

  private suspend fun kotlinSmokeTest(engine: AgentEngine, datasets: Map<String, List<String>>) {
    val tempDir = withContext(Dispatchers.IO) { Files.createTempDirectory("kotlin-diag-") }
    try {
      val planJar = extractResource("diagnostic/kotlin-diag-plan.jar", tempDir.resolve("kotlin-diag-plan.jar"))

      // protobuf DiagState(value=1): field 1, varint => [0x08, 0x01]
      val inputFile = tempDir.resolve("input.pb")
      withContext(Dispatchers.IO) { Files.write(inputFile, byteArrayOf(0x08, 0x01)) }
      val outputFile = tempDir.resolve("output.pb")

      val ctx = FederateContext(
        plan = planJar.toAbsolutePath().toString(),
        input = inputFile.toAbsolutePath().toString(),
        output = outputFile.toAbsolutePath().toString(),
        datasets = datasets,
        taskId = "", // in-worker diagnostic, no task affinity
      )

      engine.federate(ctx)
      require(Files.exists(outputFile)) { "Kotlin diagnostic: output file was not created" }
      val outputBytes = withContext(Dispatchers.IO) { Files.readAllBytes(outputFile) }
      require(outputBytes.isNotEmpty()) { "Kotlin diagnostic: output file is empty" }

      // Expected DiagState(value=2) => [0x08, 0x02] (1 input + 1 record).
      require(outputBytes.size == 2 && outputBytes[0] == 0x08.toByte() && outputBytes[1] == 0x02.toByte()) {
        "Kotlin diagnostic: unexpected output ${outputBytes.joinToString(",") { "0x%02x".format(it) }}"
      }

      log.info("Kotlin engine diagnostic passed: federate() with dataset produced correct output")
    } finally {
      deleteRecursivelyNoFollow(tempDir)
    }
  }

  private suspend fun pytorchSmokeTest(engine: AgentEngine, datasets: Map<String, List<String>>) {
    val tempDir = withContext(Dispatchers.IO) { Files.createTempDirectory("pytorch-diag-") }
    try {
      val planZip = extractResource("diagnostic/pytorch-diag-plan.zip", tempDir.resolve("plan.zip"))
      val inputStatePt = extractResource("diagnostic/input-state.pt", tempDir.resolve("input-state.pt"))
      val outputState = tempDir.resolve("output-state.pt")

      val ctx = FederateContext(
        plan = planZip.toAbsolutePath().toString(),
        input = inputStatePt.toAbsolutePath().toString(),
        output = outputState.toAbsolutePath().toString(),
        datasets = datasets,
        taskId = "", // in-worker diagnostic, no task affinity
      )

      engine.federate(ctx)
      require(Files.exists(outputState)) { "PyTorch diagnostic: output state not created" }
      require(withContext(Dispatchers.IO) { Files.size(outputState) } > 0) {
        "PyTorch diagnostic: output state is empty"
      }

      log.info("PyTorch engine diagnostic passed: federate() with dataset produced output")
    } finally {
      deleteRecursivelyNoFollow(tempDir)
    }
  }

  private fun extractResource(resource: String, target: Path): Path {
    val stream = javaClass.classLoader.getResourceAsStream(resource)
      ?: throw IllegalStateException("Diagnostic resource not found: $resource")
    stream.use { Files.copy(it, target) }
    return target
  }

  @OptIn(ExperimentalSerializationApi::class)
  private inline fun <reified T> decode(bytes: ByteArray): T =
    ProtoBuf.decodeFromByteArray(serializer<T>(), bytes)

  @OptIn(ExperimentalSerializationApi::class)
  private inline fun <reified T> encode(value: T): ByteArray =
    ProtoBuf.encodeToByteArray(serializer<T>(), value)
}
