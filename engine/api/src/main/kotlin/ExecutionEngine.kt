package org.jetbrains.ifed.engine.api

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.io.bytestring.ByteString
import java.nio.file.Path

data class PrepareEngineContext(
  val plan: ByteString, // todo: remake for path
  val serverCheckpointPath: Path,
  val outputAgentCheckpointPath: Path,
  val outputIntermediateCheckpointPath: Path,
)

data class FinalizeEngineContext(
  val plan: ByteString,
  val aggregatedCheckpointPath: Path,
  val intermediateCheckpointPath: Path,
  val outputServerCheckpointPath: Path,
)

// todo: remake api to always using file paths instead of ByteStrings
interface ExecutionEngine {
  suspend fun prepare(ctx: PrepareEngineContext)
  suspend fun aggregate(plan: ByteString, checkpoints: ReceiveChannel<ByteString>): ByteString
  suspend fun finalize(ctx: FinalizeEngineContext)

  // todo: remove this method, get client phase on sdk side, do not depend on iterationNumber
  suspend fun createAgentPlan(plan: ByteString, iterationNumber: Long?): ByteString
}
