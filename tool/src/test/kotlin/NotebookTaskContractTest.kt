package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.readValue
import org.jetbrains.ifed.common.serialize.jsonMapper
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class NotebookTaskContractTest {
  private val mapper: ObjectMapper = jsonMapper()
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)

  private fun goldenText(): String =
    requireNotNull(javaClass.classLoader.getResourceAsStream("notebook/task.golden.json")) {
      "notebook/task.golden.json not found on the test classpath"
    }.use { it.readBytes().decodeToString() }

  private fun golden(): FederatedTask = mapper.readValue(goldenText())

  @Test
  fun populationRoundTrips() {
    val population = golden().population
    assertEquals("/jetbrains/nightly", population.name)
    assertEquals(3, population.cardinality)
    assertEquals(2, population.version.min.major)
    assertEquals(1, population.version.min.minor)
    assertEquals(0, population.version.min.patch)
    assertEquals(3, population.version.max.major)
    assertEquals(0, population.version.max.minor)
    assertEquals(0, population.version.max.patch)
  }

  @Test
  fun engineTypeAndRuntimeMapRoundTrip() {
    val engine = golden().computation.engine
    assertEquals(ExecutionEngineType.PYTORCH, engine.type)
    assertEquals(mapOf("abi" to "2.0.0", "python" to "3.13", "torch" to "2.11"), engine.runtime)
  }

  @Test
  fun allThreeArtifactReferencesRoundTrip() {
    val computation = golden().computation
    assertEquals("", computation.workDir)
    assertEquals("tasks/golden/server_plan.pt", computation.serverPlan.path)
    assertEquals("aa11bb22".repeat(8), computation.serverPlan.checksum)
    assertEquals("tasks/golden/agent_plan.pt", computation.agentPlan.path)
    assertEquals("cc33dd44".repeat(8), computation.agentPlan.checksum)
    val sourceState = requireNotNull(computation.sourceState)
    assertEquals("tasks/golden/init_state.pt", sourceState.path)
    assertEquals("ee55ff66".repeat(8), sourceState.checksum)
  }

  @Test
  fun bothDataAvailabilityEntriesRoundTripIncludingExplicitNulls() {
    val policies = golden().computation.policy.dataAvailability
    assertEquals(2, policies.size)

    val iris = policies[0]
    assertEquals("Iris", iris.dataset)
    assertEquals("v3", iris.version)
    assertEquals(10, iris.minCount)
    assertEquals(25, iris.slice)
    assertEquals(
      mapOf(
        "sepal_length" to "float32", "sepal_width" to "float32",
        "petal_length" to "float32", "petal_width" to "float32", "species" to "int64",
      ),
      iris.fields,
    )

    val weights = policies[1]
    assertEquals("Weights", weights.dataset)
    assertNull(weights.version)
    assertEquals(2, weights.minCount)
    assertNull(weights.slice)
    assertEquals(mapOf("weight" to "float32"), weights.fields)
  }

  @Test
  fun assignSeparationRoundTrips() {
    assertEquals(2L, golden().computation.policy.assignSeparation.iterationDelta)
  }

  @Test
  fun everyRequirementsFieldRoundTrips() {
    val require = golden().computation.policy.require
    assertEquals(4, require.cpuCount)
    assertEquals(8192, require.memoryMb)
    assertEquals(20480L, require.diskAvailableMb)
    assertEquals(true, require.gpu)
    assertEquals(4096L, require.gpuMemoryMb)
    assertEquals(2048, require.sandboxHeapMb)
    assertEquals(listOf("linux"), require.os)
    assertEquals(listOf("x86_64", "aarch64"), require.arch)
    assertEquals(listOf("NVIDIA A100"), require.gpuName)
    assertEquals("2.*", require.runtimeVersion)
    assertEquals(listOf("2.*"), require.engineVersion)
  }

  @Test
  fun iterationCountAndMetricsRoundTrip() {
    val task = golden()
    assertEquals(7L, task.iterationCount)
    val metrics = requireNotNull(task.metrics)
    assertEquals("trackio", metrics.backend)
    assertEquals("IrisClassifier", metrics.project)
  }

  @Test
  fun anUnknownTopLevelPropertyFailsStrictDeserialization() {
    val tree = mapper.readTree(goldenText()) as ObjectNode
    tree.put("bogusTopLevelField", "surprise")
    assertThrows<UnrecognizedPropertyException> {
      mapper.readValue<FederatedTask>(mapper.writeValueAsString(tree))
    }
  }

  @Test
  fun anUnknownNestedPropertyFailsStrictDeserialization() {
    val tree = mapper.readTree(goldenText()) as ObjectNode
    val require = tree.get("computation").get("policy").get("require") as ObjectNode
    require.put("bogusNestedField", 1)
    assertThrows<UnrecognizedPropertyException> {
      mapper.readValue<FederatedTask>(mapper.writeValueAsString(tree))
    }
  }
}
