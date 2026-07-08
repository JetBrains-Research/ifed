package org.jetbrains.ifed.engine.sandbox.agent.proxy

import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironment
import org.jetbrains.ifed.engine.sandbox.pool.CommandExecutor
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPool
import org.jetbrains.ifed.sandbox.CommandType

class AgentEngineProxy(private val engineType: ExecutionEngineType, workers: WorkerPool) : AgentEngine {
  private val executor = CommandExecutor(workers, engineType)

  // Only PyTorch (pure TorchScript, no host-JVM access) may reuse workers across tasks; other engines run host-reachable code, so keep per-task recycle (affinity=taskId) to block cross-tenant leaks.
  override suspend fun federate(ctx: FederateContext) = executor.run(CommandType.CT_FEDERATE, NoopTaskEnvironment, if (engineType == ExecutionEngineType.PYTORCH) "" else ctx.taskId) {
    FederateContext(
      plan = it.source(ctx.plan),
      input = it.source(ctx.input),
      output = it.target(ctx.output),
      datasets = ctx.datasets,
      taskId = ctx.taskId,
      device = ctx.device,
      datasetSlice = ctx.datasetSlice,
    )
  }
}
