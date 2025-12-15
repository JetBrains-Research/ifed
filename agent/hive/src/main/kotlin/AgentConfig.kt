package org.jetbrains.ifed.agent.hive

data class AgentConfig(
  val version: String,
  val population: String,
  val datasets: Map<String, Sequence<Map<String, Any>>>
)
