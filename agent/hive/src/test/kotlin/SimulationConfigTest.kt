package org.jetbrains.ifed.agent.hive

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Guards the packaged /simulation.yaml shard layout. The deployed hive is the only
 * consumer of this resource; docker-compose pins it to shard 0. Parsing stays at the
 * [AgentYamlSpec] level so no dataset (huggingface/gs://) is resolved.
 */
class SimulationConfigTest {
  private fun packagedSpecs(): List<AgentYamlSpec> {
    val stream = AgentHiveControl::class.java.getResourceAsStream("/simulation.yaml")!!
    val parser = ObjectMapper(YAMLFactory())
      .registerKotlinModule()
      .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
      .configure(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY, true)
    return stream.use {
      @Suppress("UNCHECKED_CAST")
      parser.readValue(
        it,
        parser.typeFactory.constructCollectionType(List::class.java, AgentYamlSpec::class.java)
      ) as List<AgentYamlSpec>
    }
  }

  private fun populationsOnShard(specs: List<AgentYamlSpec>, shardIndex: Int?): List<String> =
    specs.filter { it.shard == null || (shardIndex != null && shardIndex in it.shard) }
      .map { it.population ?: "/" }

  @Test
  fun `bees and wasps live on shard 0`() {
    val specs = packagedSpecs()
    val demo = specs.filter { it.population == "/hive/bees" || it.population == "/hive/wasps" }
    assertTrue(demo.isNotEmpty(), "expected /hive/bees and /hive/wasps entries")
    demo.forEach { assertTrue(0 in (it.shard ?: emptyList()), "${it.population} must run on shard 0") }
  }

  @Test
  fun `trigger fleet stays off shard 0`() {
    val triggers = packagedSpecs().filter { it.population == "/hive/trigger" }
    assertTrue(triggers.isNotEmpty(), "expected /hive/trigger entries")
    triggers.forEach {
      val shards = it.shard ?: emptyList()
      assertTrue(0 !in shards, "trigger entry must not run on shard 0, got $shards")
      assertTrue(shards.isNotEmpty(), "trigger entry must be shard-pinned")
    }
  }

  @Test
  fun `shard 0 serves exactly the two hive demo agents`() {
    // Mirrors what docker-compose runs (IFED_SHARD_INDEX=0): bees+wasps, no triggers.
    val populations = populationsOnShard(packagedSpecs(), shardIndex = 0).toSet()
    assertEquals(setOf("/hive/bees", "/hive/wasps"), populations)
  }
}
