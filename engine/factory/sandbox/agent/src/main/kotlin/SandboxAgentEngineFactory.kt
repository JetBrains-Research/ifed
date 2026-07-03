package org.jetbrains.ifed.engine.factory.sandbox.agent

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.AgentEngineFactory
import org.jetbrains.ifed.engine.api.agent.DiagnoseRequest
import org.jetbrains.ifed.engine.api.agent.DiagnoseResponse
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironment
import org.jetbrains.ifed.engine.sandbox.agent.proxy.AgentEngineProxy
import org.jetbrains.ifed.engine.sandbox.common.OsPlatform
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.linux.LinuxProcessIsolationFactory
import org.jetbrains.ifed.engine.sandbox.isolation.macos.MacOsProcessIsolationFactory
import org.jetbrains.ifed.engine.sandbox.pool.CommandExecutor
import org.jetbrains.ifed.engine.sandbox.pool.ProcessWorkerRuntimeConfig
import org.jetbrains.ifed.engine.sandbox.pool.ProcessWorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPool
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkloadPidObserver
import org.jetbrains.ifed.sandbox.CommandType
import java.nio.file.Path

data class SandboxAgentEngineConfig(
  val datasetDir: String,
  val dependencyDir: Path,
  val libraryDir: Path,
  val pool: WorkerPoolConfig,
  val isolation: IsolationConfig,
  val gpuEnabled: Boolean = false,
  // Persistent, writable dir for the worker's durable rolling log file (null = worker uses its tmpdir).
  val workerLogDir: Path? = null,
)

class SandboxAgentEngineFactory(
  config: SandboxAgentEngineConfig,
  pidObserver: WorkloadPidObserver? = null,
) : AgentEngineFactory {
  private val effectiveIsolation = if (config.gpuEnabled) {
    config.isolation.copy(gpuEnabled = true)
  } else {
    config.isolation
  }
  private val isolationFactory = when (OsPlatform.current) {
    OsPlatform.MAC_OS -> MacOsProcessIsolationFactory(effectiveIsolation)
    OsPlatform.LINUX -> LinuxProcessIsolationFactory(effectiveIsolation)
    else -> throw IllegalStateException("Unsupported OS: ${OsPlatform.current}")
  }
  private val runtimes = ProcessWorkerRuntimeFactory(
    config = ProcessWorkerRuntimeConfig(
      jvmArgs = listOf(
        "--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED",
        "--add-exports=java.base/sun.nio.ch=ALL-UNNAMED",
        "--add-exports=jdk.unsupported/sun.misc=ALL-UNNAMED",
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
        "--add-opens=java.base/java.io=ALL-UNNAMED",
        "--add-opens=java.base/java.util=ALL-UNNAMED",
      ),
      args = mapOf(
        "--dataset-dir" to config.datasetDir,
        "--deps-dir" to config.dependencyDir.toString(),
      ),
      extraEnv = buildMap {
        put("LD_LIBRARY_PATH", config.libraryDir.toString())
        // Cap every native thread-pool backend to the cgroup CPU budget; OMP alone leaves
        // ATen-native/MKL/OpenBLAS pools sized to the host core count, thrashing inside the 1-CPU cgroup.
        val threads = config.isolation.cpuLimit.toString()
        put("OMP_NUM_THREADS", threads)
        put("MKL_NUM_THREADS", threads)
        put("OPENBLAS_NUM_THREADS", threads)
        put("NUMEXPR_NUM_THREADS", threads)
        put("CPUINFO_LOG_LEVEL", "0")
        config.workerLogDir?.let { put("IFED_WORKER_LOG_DIR", it.toString()) }
      },
    ),
    isolationFactory = isolationFactory,
    workerJarResourcePath = "/embedded/agent-worker.jar",
    workloadPidObserver = pidObserver,
  )
  private val workers = WorkerPool(config.pool, runtimes)

  override suspend fun start() {
    workers.start()
  }

  private val supportedTypes = setOf(ExecutionEngineType.KOTLIN, ExecutionEngineType.PYTORCH)

  override fun create(type: ExecutionEngineType): AgentEngine {
    require(type in supportedTypes) { "Unsupported engine type: $type" }
    return AgentEngineProxy(type, workers)
  }

  @OptIn(ExperimentalSerializationApi::class)
  suspend fun diagnoseAll(datasetName: String, datasetVersion: String): DiagnoseResponse {
    val executor = CommandExecutor(workers, ExecutionEngineType.KOTLIN)
    // Diagnostics run no tenant plan — no task affinity.
    val responseBytes = executor.runWithResponse(CommandType.CT_DIAGNOSE, NoopTaskEnvironment, affinityKey = "") {
      DiagnoseRequest(datasetName = datasetName, datasetVersion = datasetVersion)
    }
    return if (responseBytes.isEmpty()) {
      DiagnoseResponse()
    } else {
      ProtoBuf.decodeFromByteArray(serializer<DiagnoseResponse>(), responseBytes)
    }
  }

  override fun close() {
    workers.close()
    isolationFactory.close()
  }
}
