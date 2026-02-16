package org.jetbrains.ifed.engine.api.server

import kotlinx.serialization.Serializable

@Serializable
data class InitEngineContext(
  val planPath: String,
  val serverStatePath: String,
)

@Serializable
data class PrepareEngineContext(
  val planPath: String,
  val serverStatePath: String,
  val agentStatePath: String,
  val interStatePath: String,
)

@Serializable
data class FinalizeEngineContext(
  val planPath: String,
  val aggrStatePath: String,
  val interStatePath: String,
  val serverStatePath: String,
)

@Serializable
data class AggregateEngineContext(
  val planPath: String,
  val agentStatePaths: List<String>,
  val aggrStatePath: String,
)

@Serializable
data class CreateAgentPlanContext(
  val planPath: String,
  val iterationNumber: Long?,
  val agentPlanPath: String,
)

interface ServerEngine {
  suspend fun init(ctx: InitEngineContext)
  suspend fun prepare(ctx: PrepareEngineContext)
  suspend fun aggregate(ctx: AggregateEngineContext)
  suspend fun finalize(ctx: FinalizeEngineContext)

  // todo: remove this method, get client phase on sdk side, do not depend on iterationNumber
  suspend fun createAgentPlan(ctx: CreateAgentPlanContext)
}
