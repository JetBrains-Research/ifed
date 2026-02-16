package org.jetbrains.ifed.engine.sandbox.server.proxy

import org.jetbrains.ifed.engine.sandbox.pool.CommandExecutor
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPool
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.*
import org.jetbrains.ifed.sandbox.CommandType

class ServerEngineProxy(engineType: ExecutionEngineType, workers: WorkerPool) : ServerEngine {
  private val executor = CommandExecutor(workers, engineType)

  override suspend fun init(ctx: InitEngineContext) = executor.run(CommandType.CT_INIT) {
    InitEngineContext(
      planPath = it.source(ctx.planPath),
      serverStatePath = it.target(ctx.serverStatePath)
    )
  }

  override suspend fun prepare(ctx: PrepareEngineContext) = executor.run(CommandType.CT_PREPARE) {
    PrepareEngineContext(
      planPath = it.source(ctx.planPath),
      serverStatePath = it.source(ctx.serverStatePath),
      agentStatePath = it.target(ctx.agentStatePath),
      interStatePath = it.target(ctx.interStatePath)
    )
  }

  override suspend fun aggregate(ctx: AggregateEngineContext) = executor.run(CommandType.CT_AGGREGATE) {
    AggregateEngineContext(
      planPath = it.source(ctx.planPath),
      agentStatePaths = ctx.agentStatePaths.map { path -> it.source(path) },
      aggrStatePath = it.target(ctx.aggrStatePath)
    )
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) = executor.run(CommandType.CT_FINALIZE) {
    FinalizeEngineContext(
      planPath = it.source(ctx.planPath),
      serverStatePath = it.source(ctx.serverStatePath),
      aggrStatePath = it.target(ctx.aggrStatePath),
      interStatePath = it.target(ctx.interStatePath),
    )
  }

  override suspend fun createAgentPlan(ctx: CreateAgentPlanContext) = executor.run(CommandType.CT_AGENT_PLAN) {
    CreateAgentPlanContext(
      planPath = it.source(ctx.planPath),
      agentPlanPath = it.target(ctx.agentPlanPath),
      iterationNumber = ctx.iterationNumber
    )
  }
}
