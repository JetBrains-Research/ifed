package org.jetbrains.ifed.engine.kotlin.agent

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.kotlin.common.AgentState
import org.jetbrains.ifed.tool.KotlinTaskPlan
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private class MapDatasetStorageView(
  private val datasets: Map<String, Sequence<DatasetRecord>>
) : DatasetStorageView {
  override fun openToRead(id: DatasetIdentity): DatasetReader {
    // Try exact name:version key first, then fall back to name-only
    val data = datasets["${id.name}:${id.version}"] ?: datasets[id.name]
    ?: throw IllegalArgumentException("Dataset '${id.name}' version '${id.version}' not found")
    return object : DatasetReader {
      override suspend fun count() = data.count().toLong()
      override suspend fun iterate() = data
      override fun close() {}
    }
  }
}

class AgentEngineTest {
  @TempDir
  lateinit var tempDir: File

  private fun createEngine(datasets: Map<String, Sequence<DatasetRecord>>): KotlinAgentEngine {
    return KotlinAgentEngine(MapDatasetStorageView(datasets))
  }

  private fun createFederateContext(
    code: String,
    init: AgentState,
    datasetVersions: Map<String, List<String>> = emptyMap(),
  ): FederateContext {
    return FederateContext(
      plan = compile(code, tempDir).toString(),
      input = init.save(tempDir).toString(),
      output = tempDir.resolve("out.state").toPath().toString(),
      datasets = datasetVersions,
    )
  }

  /**
   * Compiles [code] into a JAR that includes `builders.json`, so the engine recognizes
   * builder datasets (transformer/generator) discovered via `make()` companion functions.
   * Plain `compile()` produces a JAR without `builders.json`, which causes the engine
   * to fall through to the physical-dataset path. Mirrors what `KotlinTaskPlan.serialize()`
   * does in the production tool path.
   */
  private fun compileWithBuilders(code: String, suffix: String): Path {
    val taskDir = Files.createDirectories(tempDir.toPath().resolve("task-$suffix"))
    val ktSrcDir = Files.createDirectories(taskDir.resolve("src/main/kotlin"))
    ktSrcDir.resolve("Plan.kt").toFile().writeText(code)
    val compileTmpDir = Files.createDirectories(tempDir.toPath().resolve("compile-$suffix"))
    return KotlinTaskPlan(taskDir, compileTmpDir).serialize().agentPlan
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `basic federate with all fields present`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(val x: Double, val y: Double)
      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val count = data.count()
        return ModelState(state.weights, state.bias + count)
      }
    """

    val init = AgentState(weights = listOf(1.0, 2.0), bias = 0.0)
    val dataset = sequenceOf(
      DatasetRecord(mapOf("x" to 1.0, "y" to 2.0)),
      DatasetRecord(mapOf("x" to 3.0, "y" to 4.0))
    )

    val engine = createEngine(mapOf("TrainingData" to dataset))
    val context = createFederateContext(code, init, mapOf("TrainingData" to listOf("v1")))

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    assertEquals(listOf(1.0, 2.0), result.weights)
    assertEquals(2.0, result.bias)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `optional field with default value - field missing`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(val x: Double, val weight: Double = 1.0)
      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val totalWeight = data.sumOf { it.weight }
        return ModelState(state.weights, totalWeight)
      }
    """

    val init = AgentState(weights = listOf(1.0), bias = 0.0)
    val dataset = sequenceOf(
      DatasetRecord(mapOf("x" to 1.0)),
      DatasetRecord(mapOf("x" to 2.0))
    )

    val engine = createEngine(mapOf("TrainingData" to dataset))
    val context = createFederateContext(code, init, mapOf("TrainingData" to listOf("v1")))

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    assertEquals(2.0, result.bias)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `optional field with default value - field present`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(val x: Double, val weight: Double = 1.0)
      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val totalWeight = data.sumOf { it.weight }
        return ModelState(state.weights, totalWeight)
      }
    """

    val init = AgentState(weights = listOf(1.0), bias = 0.0)
    val dataset = sequenceOf(
      DatasetRecord(mapOf("x" to 1.0, "weight" to 2.0)),
      DatasetRecord(mapOf("x" to 2.0, "weight" to 3.0))
    )

    val engine = createEngine(mapOf("TrainingData" to dataset))
    val context = createFederateContext(code, init, mapOf("TrainingData" to listOf("v1")))

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    assertEquals(5.0, result.bias)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `required field missing throws error with suggestions`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(val features: List<Double>, val label1: Double)
      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        // Force materialization to trigger validation
        val sum = data.sumOf { it.label1 }
        return ModelState(state.weights, sum)
      }
    """

    val init = AgentState(weights = listOf(1.0), bias = 0.0)
    val dataset = sequenceOf(DatasetRecord(mapOf("features" to listOf(1.0), "label" to 1.0)))

    val engine = createEngine(mapOf("TrainingData" to dataset))
    val context = createFederateContext(code, init, mapOf("TrainingData" to listOf("v1")))

    val exception = assertFailsWith<Exception> { engine.federate(context) }
    assertEquals("TrainingData.label1 is not in dataset. Maybe: 'label'?", exception.cause!!.message)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `type mismatch throws detailed error`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(val x: Double, val label: String)
      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val first = data.first()
        return ModelState(state.weights, first.x)
      }
    """

    val init = AgentState(weights = listOf(1.0), bias = 0.0)
    val dataset = sequenceOf(
      DatasetRecord(mapOf("x" to 1.0, "label" to 123.0))
    )

    val engine = createEngine(mapOf("TrainingData" to dataset))
    val context = createFederateContext(code, init, mapOf("TrainingData" to listOf("v1")))

    val exception = assertFailsWith<Exception> { engine.federate(context) }
    assertEquals("TrainingData.label is Double, not String!", exception.cause!!.message)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `collection type compatibility - ArrayList as List`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(val features: List<Double>)
      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val firstFeatures = data.first().features
        return ModelState(firstFeatures, state.bias)
      }
    """

    val init = AgentState(weights = listOf(1.0), bias = 0.0)
    val dataset = sequenceOf(DatasetRecord(mapOf("features" to arrayListOf(2.0, 3.0))))

    val engine = createEngine(mapOf("TrainingData" to dataset))
    val context = createFederateContext(code, init, mapOf("TrainingData" to listOf("v1")))

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    assertEquals(listOf(2.0, 3.0), result.weights)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `extra fields in dataset are ignored`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(val x: Double)
      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val sum = data.sumOf { it.x }
        return ModelState(state.weights, sum)
      }
    """

    val init = AgentState(weights = listOf(1.0), bias = 0.0)
    val dataset = sequenceOf(
      DatasetRecord(mapOf("x" to 1.0, "y" to 999.0, "z" to "ignored")),
      DatasetRecord(mapOf("x" to 2.0, "y" to 888.0, "z" to "also ignored"))
    )

    val engine = createEngine(mapOf("TrainingData" to dataset))
    val context = createFederateContext(code, init, mapOf("TrainingData" to listOf("v1")))

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    assertEquals(3.0, result.bias)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `multiple optional fields with mixed presence`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(
        val x: Double,
        val w1: Double = 1.0,
        val w2: Double = 2.0,
        val w3: Double = 3.0
      )
      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val sum = data.sumOf { it.w1 + it.w2 + it.w3 }
        return ModelState(state.weights, sum)
      }
    """

    val init = AgentState(weights = listOf(1.0), bias = 0.0)
    val dataset = sequenceOf(
      DatasetRecord(mapOf("x" to 1.0, "w1" to 10.0, "w2" to 20.0, "w3" to 30.0)),
      DatasetRecord(mapOf("x" to 2.0, "w1" to 5.0)),
      DatasetRecord(mapOf("x" to 3.0))
    )

    val engine = createEngine(mapOf("TrainingData" to dataset))
    val context = createFederateContext(code, init, mapOf("TrainingData" to listOf("v1")))

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    assertEquals(76.0, result.bias)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `empty dataset`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(val x: Double)
      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val count = data.count()
        return ModelState(state.weights, count.toDouble())
      }
    """

    val init = AgentState(weights = listOf(1.0, 2.0), bias = 5.0)
    val dataset = emptySequence<DatasetRecord>()

    val engine = createEngine(mapOf("TrainingData" to dataset))
    val context = createFederateContext(code, init, mapOf("TrainingData" to listOf("v1")))

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    assertEquals(0.0, result.bias)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `primitive type compatibility`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(val intVal: Int, val longVal: Long, val floatVal: Float, val boolVal: Boolean)
      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val first = data.first()
        val sum = first.intVal + first.longVal + first.floatVal
        return ModelState(state.weights, sum.toDouble())
      }
    """

    val init = AgentState(weights = listOf(1.0), bias = 0.0)
    val dataset = sequenceOf(
      DatasetRecord(mapOf("intVal" to 10, "longVal" to 20L, "floatVal" to 30.5f, "boolVal" to true))
    )

    val engine = createEngine(mapOf("TrainingData" to dataset))
    val context = createFederateContext(code, init, mapOf("TrainingData" to listOf("v1")))

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    assertEquals(60.5, result.bias)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `multiple versions concatenated in federate`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(val x: Double, val y: Double)
      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val sum = data.sumOf { it.x + it.y }
        return ModelState(state.weights, sum)
      }
    """

    val init = AgentState(weights = listOf(1.0), bias = 0.0)
    val dataV1 = sequenceOf(
      DatasetRecord(mapOf("x" to 1.0, "y" to 2.0)),
    )
    val dataV2 = sequenceOf(
      DatasetRecord(mapOf("x" to 10.0, "y" to 20.0)),
      DatasetRecord(mapOf("x" to 100.0, "y" to 200.0)),
    )

    val engine = createEngine(mapOf("TrainingData:v1" to dataV1, "TrainingData:v2" to dataV2))
    val context = createFederateContext(code, init, mapOf("TrainingData" to listOf("v1", "v2")))

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    // v1: 1+2=3, v2: 10+20=30, 100+200=300, total = 333
    assertEquals(333.0, result.bias)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `composite dataset combines all version records`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class Sample(val value: Double)
      fun federate(state: ModelState, samples: Sequence<Sample>): ModelState {
        val all = samples.map { it.value }.toList()
        return ModelState(all, all.size.toDouble())
      }
    """

    val init = AgentState(weights = emptyList(), bias = 0.0)
    val v1 = sequenceOf(
      DatasetRecord(mapOf("value" to 1.0)),
      DatasetRecord(mapOf("value" to 2.0)),
    )
    val v2 = sequenceOf(
      DatasetRecord(mapOf("value" to 3.0)),
      DatasetRecord(mapOf("value" to 4.0)),
      DatasetRecord(mapOf("value" to 5.0)),
    )

    val engine = createEngine(mapOf("Sample:v1" to v1, "Sample:v2" to v2))
    val context = createFederateContext(code, init, mapOf("Sample" to listOf("v1", "v2")))

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    // All 5 records from both versions present, in order
    assertEquals(listOf(1.0, 2.0, 3.0, 4.0, 5.0), result.weights)
    assertEquals(5.0, result.bias)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `multiple datasets with different schemas`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(val x: Double, val y: Double)
      data class ValidationData(val feature: Double, val label: Double)

      fun federate(
        state: ModelState,
        training: Sequence<TrainingData>,
        validation: Sequence<ValidationData>
      ): ModelState {
        val trainingCount = training.count()
        val validationCount = validation.count()
        val totalCount = trainingCount + validationCount
        return ModelState(state.weights, totalCount.toDouble())
      }
    """

    val init = AgentState(weights = listOf(1.0, 2.0), bias = 0.0)
    val training = sequenceOf(
      DatasetRecord(mapOf("x" to 1.0, "y" to 2.0)),
      DatasetRecord(mapOf("x" to 3.0, "y" to 4.0)),
      DatasetRecord(mapOf("x" to 5.0, "y" to 6.0))
    )
    val validation = sequenceOf(
      DatasetRecord(mapOf("feature" to 10.0, "label" to 20.0)),
      DatasetRecord(mapOf("feature" to 30.0, "label" to 40.0))
    )

    val engine = createEngine(mapOf("TrainingData" to training, "ValidationData" to validation))
    val context = createFederateContext(code, init, mapOf("TrainingData" to listOf("v1"), "ValidationData" to listOf("v1")))

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    assertEquals(5.0, result.bias)
  }

  // ---------------------------------------------------------------------------
  // slice behavior
  // ---------------------------------------------------------------------------

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `physical dataset with slice truncates to last N records`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(val x: Double)
      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val count = data.count()
        return ModelState(state.weights, count.toDouble())
      }
    """

    val init = AgentState(weights = emptyList(), bias = 0.0)
    // 100 records, slice = 7 -> federate function should see exactly 7
    val dataset = (1..100).asSequence().map { i -> DatasetRecord(mapOf("x" to i.toDouble())) }

    val engine = createEngine(mapOf("TrainingData" to dataset))
    val context = FederateContext(
      plan = compile(code, tempDir).toString(),
      input = init.save(tempDir).toString(),
      output = tempDir.resolve("out_slice_phys.state").toPath().toString(),
      datasets = mapOf("TrainingData" to listOf("v1")),
      datasetSlice = mapOf("TrainingData" to 7),
    )

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    assertEquals(7.0, result.bias, "federate should see exactly 7 records when slice=7")
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `physical dataset with no slice in context sees all records`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(val x: Double)
      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val count = data.count()
        return ModelState(state.weights, count.toDouble())
      }
    """

    val init = AgentState(weights = emptyList(), bias = 0.0)
    val dataset = (1..100).asSequence().map { i -> DatasetRecord(mapOf("x" to i.toDouble())) }

    val engine = createEngine(mapOf("TrainingData" to dataset))
    // datasetSlice is empty map (default) - no slicing applied
    val context = FederateContext(
      plan = compile(code, tempDir).toString(),
      input = init.save(tempDir).toString(),
      output = tempDir.resolve("out_no_slice.state").toPath().toString(),
      datasets = mapOf("TrainingData" to listOf("v1")),
    )

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    assertEquals(100.0, result.bias, "all 100 records should be visible when no slice is set")
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `slice returns the last N records not the first N`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(val x: Double)
      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val sum = data.sumOf { it.x }
        return ModelState(state.weights, sum)
      }
    """

    val init = AgentState(weights = emptyList(), bias = 0.0)
    // Records with values 1..10; last 3 are 8,9,10 → sum = 27
    val dataset = (1..10).asSequence().map { i -> DatasetRecord(mapOf("x" to i.toDouble())) }

    val engine = createEngine(mapOf("TrainingData" to dataset))
    val context = FederateContext(
      plan = compile(code, tempDir).toString(),
      input = init.save(tempDir).toString(),
      output = tempDir.resolve("out_last_n.state").toPath().toString(),
      datasets = mapOf("TrainingData" to listOf("v1")),
      datasetSlice = mapOf("TrainingData" to 3),
    )

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    // Last 3 of [1..10] are [8, 9, 10], sum = 27
    assertEquals(27.0, result.bias, "slice should return last 3 records (8, 9, 10)")
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `transformer builder with slice applies tail to output records`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class Source(val x: Double)
      data class Filtered(val x: Double) {
        companion object {
          // keep only even-valued records (filters out half)
          fun make(s: Source): Filtered? = if (s.x.toInt() % 2 == 0) Filtered(s.x) else null
        }
      }
      fun federate(state: ModelState, data: Sequence<Filtered>): ModelState {
        val count = data.count()
        return ModelState(state.weights, count.toDouble())
      }
    """

    val init = AgentState(weights = emptyList(), bias = 0.0)
    // 10 source records: 1..10; even ones (2,4,6,8,10) pass the filter → 5 output records
    // slice = 3 on output → last 3 output records → count = 3
    val dataset = (1..10).asSequence().map { i -> DatasetRecord(mapOf("x" to i.toDouble())) }

    val engine = createEngine(mapOf("Source" to dataset))
    val context = FederateContext(
      plan = compileWithBuilders(code, "builder-slice").toString(),
      input = init.save(tempDir).toString(),
      output = tempDir.resolve("out_builder_slice.state").toPath().toString(),
      datasets = mapOf("Source" to listOf("v1")),
      datasetSlice = mapOf("Filtered" to 3),
    )

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    assertEquals(3.0, result.bias, "slice=3 on transformer output should yield 3 records")
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `generator with slice acts as head-cap producing exactly slice records`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class Generated(val x: Double) {
        companion object {
          // Stateless generator: always returns a fixed record; never returns null.
          // The engine caps it via take(min(GENERATOR_LIMIT, slice)).
          fun make(): Generated? = Generated(1.0)
        }
      }
      fun federate(state: ModelState, data: Sequence<Generated>): ModelState {
        val count = data.count()
        return ModelState(state.weights, count.toDouble())
      }
    """

    val init = AgentState(weights = emptyList(), bias = 0.0)

    val engine = createEngine(emptyMap())
    val context = FederateContext(
      plan = compileWithBuilders(code, "gen-slice").toString(),
      input = init.save(tempDir).toString(),
      output = tempDir.resolve("out_gen_slice.state").toPath().toString(),
      datasets = emptyMap(),
      datasetSlice = mapOf("Generated" to 4),
    )

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    assertEquals(4.0, result.bias, "generator with slice=4 should produce exactly 4 records")
  }
}
