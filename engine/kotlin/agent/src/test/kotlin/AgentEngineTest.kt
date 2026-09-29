package org.jetbrains.ifed.engine.kotlin.agent

import org.jetbrains.ifed.engine.api.common.*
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
      taskId = "",
    )
  }

  @Test
  fun `reader acquisition and iteration failures close every opened version`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class BaseRecord(val x: Double)
      data class TrainingDataRecord(val x: Double) {
        companion object {
          fun make(record: BaseRecord): TrainingDataRecord = TrainingDataRecord(record.x)
        }
      }
      fun federate(state: ModelState, data: Sequence<TrainingDataRecord>): ModelState = state
    """.trimIndent()
    val context = createFederateContext(code, AgentState(weights = emptyList(), bias = 0.0))
    for (builder in listOf(false, true)) {
      val plan = if (builder) enrichWithBuilder(Path.of(context.plan), "TrainingData", "Base").toString() else context.plan
      for (scenario in listOf("open", "cancel", "iterate")) {
        val closed = mutableListOf<String>()
        val failure = if (scenario == "cancel") java.util.concurrent.CancellationException("cancelled")
          else IllegalStateException("reader failed")
        val cleanup = IllegalArgumentException("close failed")
        val storage = object : DatasetStorageView {
          override fun openToRead(id: DatasetIdentity): DatasetReader {
            if (id.version == "v2" && scenario != "iterate") throw failure
            return object : DatasetReader {
              override suspend fun count() = 0L
              override suspend fun iterate(): Sequence<DatasetRecord> = throw failure
              override fun close() {
                closed.add(id.version)
                if (id.version == "v1") throw cleanup
              }
            }
          }
        }
        val caught = assertFailsWith<Exception> {
          KotlinAgentEngine(storage).federate(context.copy(plan = plan,
            datasets = mapOf((if (builder) "Base" else "TrainingData") to listOf("v1", "v2"))))
        }
        kotlin.test.assertSame(failure, caught)
        assertEquals(if (scenario == "iterate") listOf("v2", "v1") else listOf("v1"), closed)
        assertEquals(listOf(cleanup), caught.suppressed.toList())
      }
    }
  }

  @Test
  fun `reflection preserves cancellation and allocation failures`() = runBlocking {
    for (type in listOf("java.util.concurrent.CancellationException", "java.lang.OutOfMemoryError")) {
      val code = """
        data class ModelState(val weights: List<Double>, val bias: Double)
        fun federate(state: ModelState): ModelState { throw $type("PRIVATE_SENTINEL") }
      """.trimIndent()
      val context = createFederateContext(code, AgentState(weights = listOf(1.0), bias = 0.0))
      val error = assertFailsWith<Throwable> { createEngine(emptyMap()).federate(context) }
      assertEquals(type, error.javaClass.name)
    }
  }

  @Test
  fun `user failure reports original Kotlin line without private exception text`() = runBlocking {
    val code = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      fun federate(state: ModelState): ModelState {
        error("PRIVATE_SENTINEL")
      }
    """.trimIndent()
    val context = createFederateContext(code, AgentState(weights = listOf(1.0), bias = 0.0))
    val error = assertFailsWith<ExecutionFailure> { createEngine(emptyMap()).federate(context) }
    assertEquals(ExecutionStage.FEDERATION, error.stage)
    assertEquals("federate", error.context!!.location!!.function)
    assertEquals(3, error.context!!.location!!.line)
    kotlin.test.assertFalse(error.message.orEmpty().contains("PRIVATE_SENTINEL"))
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
    val detail = exception.diagnosedFailure()!!
    assertEquals(FailureReason.DATASET_FIELD_INVALID, detail.reason)
    assertEquals("label1", detail.context!!.fields.single().field.name)
    assertEquals("TrainingData", detail.context!!.fields.single().field.dataset)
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
    val field = exception.diagnosedFailure()!!.context!!.fields.single()
    assertEquals("label", field.field.name)
    assertEquals(TensorDescription(DiagnosticType.STRING, emptyList()), field.expected)
    assertEquals(TensorDescription(DiagnosticType.FLOAT64, emptyList()), field.actual)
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
      taskId = "",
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
    val planJar = enrichWithBuilder(rawJar, datasetName = "Synthetic")

    val engine = createEngine(emptyMap())
    val init = AgentState(weights = emptyList(), bias = 0.0)
    val inputPath = init.save(tempDir, "init.state").toString()

    val ctx1 = FederateContext(
      plan = planJar.toString(),
      input = inputPath,
      output = tempDir.resolve("out1.state").toPath().toString(),
      datasets = emptyMap(),
      taskId = "",
    )
    engine.federate(ctx1)
    val result1 = AgentState.load(Path.of(ctx1.output))
    assertEquals(5.0, result1.bias, "iteration 1 should generate 5 records")

    val ctx2 = FederateContext(
      plan = planJar.toString(),
      input = inputPath,
      output = tempDir.resolve("out2.state").toPath().toString(),
      datasets = emptyMap(),
      taskId = "",
    )
    engine.federate(ctx2)
    val result2 = AgentState.load(Path.of(ctx2.output))
    assertEquals(
      5.0, result2.bias,
      "iteration 2 should also generate 5 records — the companion-object counter must reset between federate calls"
    )
  }

  private fun enrichWithBuilder(jar: Path, datasetName: String, baseDataset: String? = null): Path {
    val enriched = tempDir.resolve("plan-with-builders-${System.nanoTime()}.jar").toPath()
    ZipFile(jar.toFile()).use { original ->
      ZipOutputStream(enriched.toFile().outputStream()).use { out ->
        for (entry in original.entries()) {
          out.putNextEntry(ZipEntry(entry.name))
          original.getInputStream(entry).use { it.copyTo(out) }
          out.closeEntry()
        }
        out.putNextEntry(ZipEntry("builders.json"))
        val base = baseDataset?.let { "\"$it\"" } ?: "null"
        out.write("""{"$datasetName":{"function_name":"$datasetName","base_dataset":$base}}""".toByteArray())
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
      taskId = "",
    )

    engine.federate(context)
    val result = AgentState.load(Path.of(context.output))
    // First 3 of [1..10] are [1, 2, 3], sum = 6
    assertEquals(6.0, result.bias, "slice should return first 3 records (1, 2, 3)")
  }

}
