package org.jetbrains.ifed.engine.api

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.io.bytestring.ByteString
import java.nio.file.Path

data class InitEngineContext(
  val plan: ByteString,
  val serverStatePath: Path,
)

data class PrepareEngineContext(
  val plan: ByteString,
  val serverStatePath: Path,
  val agentStatePath: Path,
  val interStatePath: Path,
)

data class FinalizeEngineContext(
  val plan: ByteString,
  val aggrStatePath: Path,
  val interStatePath: Path,
  val serverStatePath: Path,
)

data class AggregateEngineContext(
  val plan: ByteString,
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
  suspend fun createAgentPlan(planBytes: ByteString, iterationNumber: Long?): ByteString
}
