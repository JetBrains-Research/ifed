package org.jetbrains.ifed.agent.hive

data class HiveDatasetConfig(
  val name: String,
  val schema: Map<String, String>,
  val records: Sequence<Map<String, Any>>,
)

data class HiveAgentConfig(
  val version: String,
  val population: String,
  val datasets: List<HiveDatasetConfig>,
)
