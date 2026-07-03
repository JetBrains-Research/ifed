package org.jetbrains.ifed.engine.sandbox.agent.proxy

import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironment
import org.jetbrains.ifed.engine.sandbox.pool.CommandExecutor
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPool
import org.jetbrains.ifed.sandbox.CommandType

class AgentEngineProxy(engineType: ExecutionEngineType, workers: WorkerPool) : AgentEngine {
  private val executor = CommandExecutor(workers, engineType)

  override suspend fun federate(ctx: FederateContext) = executor.run(CommandType.CT_FEDERATE, NoopTaskEnvironment, ctx.taskId) {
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
