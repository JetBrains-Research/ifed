package org.jetbrains.ifed.engine.server.sandbox.factory

import CommandExecutor
import WorkerPool
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.*
import org.jetbrains.ifed.sandbox.CommandType

class ServerEngineProxy(engineType: ExecutionEngineType, workers: WorkerPool) : ServerEngine {
  private val executor = CommandExecutor(workers, engineType)

  override suspend fun init(ctx: InitEngineContext) = executor.run(CommandType.CT_INIT) {
    InitEngineContext(
      planPath = it.inn(ctx.planPath),
      serverStatePath = it.out(ctx.serverStatePath)
    )
  }

  override suspend fun prepare(ctx: PrepareEngineContext) = executor.run(CommandType.CT_PREPARE) {
    PrepareEngineContext(
      planPath = it.inn(ctx.planPath),
      serverStatePath = it.inn(ctx.serverStatePath),
      agentStatePath = it.out(ctx.agentStatePath),
      interStatePath = it.out(ctx.interStatePath)
    )
  }

  override suspend fun aggregate(ctx: AggregateEngineContext) = executor.run(CommandType.CT_AGGREGATE) {
    AggregateEngineContext(
      planPath = it.inn(ctx.planPath),
      agentStatePaths = ctx.agentStatePaths.map { path -> it.inn(path) },
      aggrStatePath = it.out(ctx.aggrStatePath)
    )
  }

  override suspend fun finalize(ctx: FinalizeEngineContext) = executor.run(CommandType.CT_FINALIZE) {
    FinalizeEngineContext(
      planPath = it.inn(ctx.planPath),
      serverStatePath = it.inn(ctx.serverStatePath),
      aggrStatePath = it.out(ctx.aggrStatePath),
      interStatePath = it.out(ctx.interStatePath),
    )
  }

  override suspend fun createAgentPlan(ctx: CreateAgentPlanContext) = executor.run(CommandType.CT_AGENT_PLAN) {
    CreateAgentPlanContext(
      planPath = it.inn(ctx.planPath),
      agentPlanPath = it.out(ctx.agentPlanPath),
      iterationNumber = ctx.iterationNumber
    )
  }
}
