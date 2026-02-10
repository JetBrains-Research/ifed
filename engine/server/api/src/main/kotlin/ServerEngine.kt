package org.jetbrains.ifed.engine.server.api

import java.nio.file.Path

data class InitEngineContext(
  val plan: Path,
  val serverStatePath: Path,
)

data class PrepareEngineContext(
  val plan: Path,
  val serverStatePath: Path,
  val agentStatePath: Path,
  val interStatePath: Path,
)

data class FinalizeEngineContext(
  val plan: Path,
  val aggrStatePath: Path,
  val interStatePath: Path,
  val serverStatePath: Path,
)

data class AggregateEngineContext(
  val plan: Path,
  val agentStatePaths: List<Path>,
  val aggrStatePath: Path,
)

data class CreateAgentPlanContext(
  val plan: Path,
  val iterationNumber: Long?,
  val agentPlan: Path,
)

interface ServerEngine {
  suspend fun init(ctx: InitEngineContext)
  suspend fun prepare(ctx: PrepareEngineContext)
  suspend fun aggregate(ctx: AggregateEngineContext)
  suspend fun finalize(ctx: FinalizeEngineContext)

  // todo: remove this method, get client phase on sdk side, do not depend on iterationNumber
  suspend fun createAgentPlan(ctx: CreateAgentPlanContext)
}
