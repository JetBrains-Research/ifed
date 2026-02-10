package org.jetbrains.ifed.engine.server.api

import java.io.InputStream
import java.nio.file.Path

data class InitEngineContext(
  val plan: InputStream, // todo: like Path
  val serverStatePath: Path,
)

data class PrepareEngineContext(
  val plan: InputStream,
  val serverStatePath: Path,
  val agentStatePath: Path,
  val interStatePath: Path,
)

data class FinalizeEngineContext(
  val plan: InputStream,
  val aggrStatePath: Path,
  val interStatePath: Path,
  val serverStatePath: Path,
)

data class AggregateEngineContext(
  val plan: InputStream,
  val agentStatePaths: List<Path>,
  val aggrStatePath: Path,
)

interface ServerEngine {
  suspend fun init(ctx: InitEngineContext)
  suspend fun prepare(ctx: PrepareEngineContext)
  suspend fun aggregate(ctx: AggregateEngineContext)
  suspend fun finalize(ctx: FinalizeEngineContext)

  // todo: remove this method, get client phase on sdk side, do not depend on iterationNumber
  // todo: pass the context
  suspend fun createAgentPlan(planBytes: InputStream, iterationNumber: Long?): InputStream
}
