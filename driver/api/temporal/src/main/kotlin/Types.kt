package org.jetbrains.ifed.driver.api.temporal

data class AgentSubmission(
  val agentId: String,
  val checksum: String,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this("", "")
}
