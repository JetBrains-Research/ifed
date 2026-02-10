package org.jetbrains.ifed.engine.agentSide.api

import org.jetbrains.ifed.dataset.api.DatasetRecord
import java.io.InputStream
import java.nio.file.Path

data class FederateContext(
  val plan: InputStream,
  val input: Path,
  val output: Path,
  val getDataset: suspend (String) -> Sequence<DatasetRecord>
)

interface AgentEngine {
  suspend fun federate(ctx: FederateContext)
}
