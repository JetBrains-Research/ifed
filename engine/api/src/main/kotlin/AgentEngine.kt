package org.jetbrains.ifed.engine.api

import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.dataset.api.DatasetRecord
import java.nio.file.Path

data class FederateContext(
  val plan: ByteString,
  val input: Path,
  val output: Path,
  val getDataset: suspend (String) -> Sequence<DatasetRecord>
)

interface AgentEngine {
  suspend fun federate(ctx: FederateContext)
}
