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
import org.jetbrains.ifed.engine.sandbox.pool.*

data class SandboxAgentEngineConfig(
  val datasetDir: String,
  val pool: WorkerPoolConfig,
  val isolation: IsolationConfig,
)

class SandboxAgentEngineFactory(
  config: SandboxAgentEngineConfig,
  pidObserver: WorkloadPidObserver? = null,
) : AgentEngineFactory {
  private val isolationFactory: ProcessIsolationFactory = when (OsPlatform.current) {
    OsPlatform.MAC_OS -> MacOsProcessIsolationFactory(config.isolation)
    OsPlatform.LINUX -> LinuxProcessIsolationFactory(config.isolation)
    else -> throw IllegalStateException("Unsupported OS: ${OsPlatform.current}")
  }
  private val runtimes = ProcessWorkerRuntimeFactory(
    config = ProcessWorkerRuntimeConfig(
      jvmArgs = listOf(
        "--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED",
        "--add-exports=java.base/sun.nio.ch=ALL-UNNAMED",
        "--add-exports=jdk.unsupported/sun.misc=ALL-UNNAMED",
        "--add-exports=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED",
        "--add-opens=jdk.compiler/com.sun.tools.javac=ALL-UNNAMED",
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
        "--add-opens=java.base/java.io=ALL-UNNAMED",
        "--add-opens=java.base/java.util=ALL-UNNAMED",
      ),
      extraArgs = listOf("--dataset-dir", config.datasetDir),
    ),
    isolationFactory = isolationFactory,
    workerJarResourcePath = "/embedded/agent-worker.jar",
    workloadPidObserver = pidObserver,
  )
  private val workers = WorkerPool(config.pool, runtimes)

  override suspend fun start() {
    workers.start()
  }

  override fun create(type: ExecutionEngineType): AgentEngine = when (type) {
    ExecutionEngineType.KOTLIN -> AgentEngineProxy(ExecutionEngineType.KOTLIN, workers)
    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }

  override fun close() {
    workers.close()
    isolationFactory.close()
  }
}
