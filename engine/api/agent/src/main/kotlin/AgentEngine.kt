package org.jetbrains.ifed.engine.api.agent

import kotlinx.serialization.Serializable

@Serializable
data class FederateContext(
  val plan: String,
  val input: String,
  val output: String,
  val datasets: Map<String, List<String>>,
  // Task identity the sandbox proxy routes/recycles workers by (WorkerPool); required, no default, so isolation can't be silently disabled.
  val taskId: String,
  val device: String? = null,
  val allowCpuFallback: Boolean = false,
  val datasetSlice: Map<String, Int> = emptyMap(),
)

interface AgentEngine {
  suspend fun federate(ctx: FederateContext)
}
