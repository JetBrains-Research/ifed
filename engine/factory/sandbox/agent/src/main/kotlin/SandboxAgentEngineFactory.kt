package org.jetbrains.ifed.engine.factory.sandbox.agent

import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.AgentEngineFactory
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.sandbox.agent.proxy.AgentEngineProxy
import org.jetbrains.ifed.engine.sandbox.common.OsPlatform
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import org.jetbrains.ifed.engine.sandbox.isolation.linux.LinuxProcessIsolationFactory
import org.jetbrains.ifed.engine.sandbox.isolation.macos.MacOsProcessIsolationFactory
import org.jetbrains.ifed.engine.sandbox.pool.ProcessWorkerRuntimeConfig
import org.jetbrains.ifed.engine.sandbox.pool.ProcessWorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPool
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkloadPidObserver
import java.nio.file.Path

data class SandboxAgentEngineConfig(
  val datasetDir: String,
  val shareDir: Path? = null,
  val pool: WorkerPoolConfig,
  val isolation: IsolationConfig,
)

class SandboxAgentEngineFactory(
  config: SandboxAgentEngineConfig,
  pidObserver: WorkloadPidObserver? = null,
) : AgentEngineFactory {
  private val isolationConfig = config.shareDir?.let { share ->
    config.isolation.copy(readablePaths = config.isolation.readablePaths + listOf(share))
  } ?: config.isolation
  private val isolationFactory: ProcessIsolationFactory = when (OsPlatform.current) {
    OsPlatform.MAC_OS -> MacOsProcessIsolationFactory(isolationConfig)
    OsPlatform.LINUX -> LinuxProcessIsolationFactory(isolationConfig)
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
      extraArgs = buildList {
        add("--dataset-dir"); add(config.datasetDir)
        config.shareDir?.let { add("--share"); add(it.toString()) }
      },
      extraEnv = buildMap {
        config.shareDir?.let { put("LD_LIBRARY_PATH", it.toString()) }
        put("OMP_NUM_THREADS", "1")
        put("CPUINFO_LOG_LEVEL", "0")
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

  override fun close() {
    workers.close()
    isolationFactory.close()
  }
}
