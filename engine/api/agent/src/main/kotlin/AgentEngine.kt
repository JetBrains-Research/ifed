package org.jetbrains.ifed.engine.api.agent

import kotlinx.serialization.Serializable
import org.jetbrains.ifed.dataset.api.DatasetRecord

typealias DatasetGetter = suspend (String) -> Sequence<DatasetRecord>

@Serializable
data class FederateContext(
  val plan: String,
  val input: String,
  val output: String,
)

interface AgentEngine {
  suspend fun federate(ctx: FederateContext)
}
