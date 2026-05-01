package org.jetbrains.ifed.engine.kotlin.agent

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.kotlin.common.AgentState
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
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
  fun `physical dataset with slice truncates to first N records`() = runBlocking {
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
  fun `generator companion-object state resets across federate iterations`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class SyntheticRecord(val x: Int) {
        companion object {
          var counter = 0
          fun make(): SyntheticRecord? {
            if (counter >= 5) return null
            counter++
            return SyntheticRecord(x = counter)
          }
        }
      }
      fun federate(state: ModelState, synthetic: Sequence<SyntheticRecord>): ModelState {
        val count = synthetic.count()
        return ModelState(state.weights, count.toDouble())
      }
    """

    val rawJar = compile(code, tempDir)
    val planJar = enrichWithGeneratorBuilder(rawJar, datasetName = "Synthetic")

    val engine = createEngine(emptyMap())
    val init = AgentState(weights = emptyList(), bias = 0.0)
    val inputPath = init.save(tempDir, "init.state").toString()

    val ctx1 = FederateContext(
      plan = planJar.toString(),
      input = inputPath,
      output = tempDir.resolve("out1.state").toPath().toString(),
      datasets = emptyMap(),
    )
    engine.federate(ctx1)
    val result1 = AgentState.load(Path.of(ctx1.output))
    assertEquals(5.0, result1.bias, "iteration 1 should generate 5 records")

    val ctx2 = FederateContext(
      plan = planJar.toString(),
      input = inputPath,
      output = tempDir.resolve("out2.state").toPath().toString(),
      datasets = emptyMap(),
    )
    engine.federate(ctx2)
    val result2 = AgentState.load(Path.of(ctx2.output))
    assertEquals(
      5.0, result2.bias,
      "iteration 2 should also generate 5 records — the companion-object counter must reset between federate calls"
    )
  }

  private fun enrichWithGeneratorBuilder(jar: Path, datasetName: String): Path {
    val enriched = tempDir.resolve("plan-with-builders-${System.nanoTime()}.jar").toPath()
    ZipFile(jar.toFile()).use { original ->
      ZipOutputStream(enriched.toFile().outputStream()).use { out ->
        for (entry in original.entries()) {
          out.putNextEntry(ZipEntry(entry.name))
          original.getInputStream(entry).use { it.copyTo(out) }
          out.closeEntry()
        }
        out.putNextEntry(ZipEntry("builders.json"))
        out.write("""{"$datasetName":{"function_name":"$datasetName","base_dataset":null}}""".toByteArray())
        out.closeEntry()
      }
    }
    return enriched
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `slice returns the first N records`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(val x: Double)
      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val sum = data.sumOf { it.x }
        return ModelState(state.weights, sum)
      }
    """

    val init = AgentState(weights = emptyList(), bias = 0.0)
    // Records with values 1..10; first 3 are 1,2,3 → sum = 6
    val dataset = (1..10).asSequence().map { i -> DatasetRecord(mapOf("x" to i.toDouble())) }

    val engine = createEngine(mapOf("TrainingData" to dataset))
    val context = FederateContext(
      plan = compile(code, tempDir).toString(),
      input = init.save(tempDir).toString(),
      output = tempDir.resolve("out_first_n.state").toPath().toString(),
      datasets = mapOf("TrainingData" to listOf("v1")),
      datasetSlice = mapOf("TrainingData" to 3),
    )

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    // First 3 of [1..10] are [1, 2, 3], sum = 6
    assertEquals(6.0, result.bias, "slice should return first 3 records (1, 2, 3)")
  }

}
