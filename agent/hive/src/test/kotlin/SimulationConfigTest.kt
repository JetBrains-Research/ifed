package org.jetbrains.ifed.agent.hive

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SimulationConfigTest {
  @TempDir
  lateinit var directory: Path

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
  fun `packaged config contains only public demo agents`() {
    assertEquals(setOf("/hive/bees", "/hive/wasps"), packagedSpecs().map { it.population }.toSet())
  }

  @Test
  fun `packaged simulation has no hosted dataset identifiers`() {
    val text = AgentHiveControl::class.java.getResourceAsStream("/simulation.yaml")!!
      .bufferedReader().use { it.readText() }
    assertFalse("gs://ifed-" in text)
    assertFalse("packages.jetbrains.team" in text)
  }

  @Test
  fun `shard 0 serves exactly the two hive demo agents`() {
    val populations = populationsOnShard(packagedSpecs(), shardIndex = 0).toSet()
    assertEquals(setOf("/hive/bees", "/hive/wasps"), populations)
  }

  @Test
  fun `external config provides an isolated shard population`() {
    val path = directory.resolve("agents.yaml")
    path.writeText(
      """
      - version: "1.0.0"
        population: /hive/pilot
        shard: [4]
        datasets:
          - name: Counts
            schema: { count: int32 }
            values: [{ count: 11 }]
      """.trimIndent()
    )

    val control = AgentHiveControl()
    val agents = control.loadConfigs(path, shardIndex = 4)
    assertEquals(1, agents.size)
    assertEquals("/hive/pilot", agents.single().population)
    assertEquals(emptyList<HiveAgentConfig>(), control.loadConfigs(path, shardIndex = 0))
  }
}
