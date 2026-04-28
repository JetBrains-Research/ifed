package org.jetbrains.ifed.engine.api.agent

import kotlinx.serialization.Serializable

@Serializable
data class FederateContext(
  val plan: String,
  val input: String,
  val output: String,
  val datasets: Map<String, List<String>>,
  val device: String? = null,
  val datasetSlice: Map<String, Int> = emptyMap(),
)

interface AgentEngine {
  suspend fun federate(ctx: FederateContext)
}
