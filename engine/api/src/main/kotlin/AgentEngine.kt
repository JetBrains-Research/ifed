package org.jetbrains.ifed.engine.api

import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.dataset.api.DatasetRecord
import java.nio.file.Path

// todo: separate api.agent into sep module
data class FederateContext(
  val plan: ByteString,
  val input: Path,
  val output: Path,
  val datasets: Map<String, Sequence<DatasetRecord>>
)

interface AgentEngine {
  suspend fun federate(ctx: FederateContext)
}
