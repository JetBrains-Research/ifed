package org.jetbrains.ifed.agent.hive

import org.jetbrains.ifed.population.Version

data class AgentConfig(
  val version: Version,
  val population: String,
  val apps: List<AgentAppConfig>
)

data class AgentAppConfig(
  val name: String,
  val datasets: List<AgentDatasetConfig>
)

data class AgentDatasetConfig(
  val name: String,
  val data: List<Map<String, Any?>>
)
