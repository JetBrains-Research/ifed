package org.jetbrains.ifed.driver.api.temporal

data class AgentSubmission(
  val agentId: String,
  val checksum: String, // todo: rm in favor to readiness
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this("", "")
}
