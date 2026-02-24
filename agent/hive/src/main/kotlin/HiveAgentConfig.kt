package org.jetbrains.ifed.agent.hive

data class HiveAgentConfig(
  val version: String,
  val population: String,
  val datasets: Map<String, Sequence<Map<String, Any>>>
)
