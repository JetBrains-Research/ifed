package org.jetbrains.ifed.engine.api.agent

import kotlinx.serialization.Serializable

@Serializable
data class FederateContext(
  val plan: String,
  val input: String,
  val output: String,
  val datasetVersions: Map<String, String> = emptyMap(),
)

interface AgentEngine {
  suspend fun federate(ctx: FederateContext)
}
