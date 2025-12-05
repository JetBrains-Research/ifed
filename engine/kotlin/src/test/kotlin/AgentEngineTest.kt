package org.jetbrains.ifed.engine.kotlin

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.engine.api.FederateContext
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
data class ModelState(val weights: List<Double>, val bias: Double)

class AgentEngineTest {
  @TempDir
  lateinit var tempDir: File

  @OptIn(ExperimentalSerializationApi::class)
  private fun createContext(
    initialState: ModelState,
    script: String,
    datasets: Map<String, Sequence<DatasetRecord>>
  ): FederateContext {
    val inputFile = tempDir.resolve("input-${System.nanoTime()}.bin")
    val outputFile = tempDir.resolve("output-${System.nanoTime()}.bin")

    inputFile.createNewFile()
    inputFile.writeBytes(ProtoBuf.encodeToByteArray(ModelState.serializer(), initialState))

    return FederateContext(
      plan = compile(script, tempDir),
      input = inputFile.toPath(),
      output = outputFile.toPath(),
      datasets = datasets
    )
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `basic federate with all fields present`() = runBlocking {
    val script = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class ModelState(val weights: List<Double>, val bias: Double)
      @Serializable
      data class TrainingData(val x: Double, val y: Double)

      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val count = data.count()
        return ModelState(state.weights, state.bias + count)
      }
    """.trimIndent()

    val initialState = ModelState(weights = listOf(1.0, 2.0), bias = 0.0)
    val trainingData = sequenceOf(
      DatasetRecord(mapOf("x" to 1.0, "y" to 2.0)),
      DatasetRecord(mapOf("x" to 3.0, "y" to 4.0))
    )

    val context = createContext(initialState, script, mapOf("data" to trainingData))
    val engine = KotlinAgentEngine()
    engine.federate(context)

    val result = ProtoBuf.decodeFromByteArray(ModelState.serializer(), context.output.toFile().readBytes())
    assertEquals(listOf(1.0, 2.0), result.weights)
    assertEquals(2.0, result.bias)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `optional field with default value - field missing`() = runBlocking {
    val script = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class ModelState(val weights: List<Double>, val bias: Double)
      @Serializable
      data class TrainingData(val x: Double, val weight: Double = 1.0)

      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val totalWeight = data.sumOf { it.weight }
        return ModelState(state.weights, totalWeight)
      }
    """.trimIndent()

    val initialState = ModelState(weights = listOf(1.0), bias = 0.0)
    // 'weight' field is missing - should use default value 1.0
    val trainingData = sequenceOf(
      DatasetRecord(mapOf("x" to 1.0)),
      DatasetRecord(mapOf("x" to 2.0))
    )

    val context = createContext(initialState, script, mapOf("data" to trainingData))
    val engine = KotlinAgentEngine()
    engine.federate(context)

    val result = ProtoBuf.decodeFromByteArray(ModelState.serializer(), context.output.toFile().readBytes())
    assertEquals(2.0, result.bias) // 1.0 + 1.0 = 2.0 (default values)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `optional field with default value - field present`() = runBlocking {
    val script = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class ModelState(val weights: List<Double>, val bias: Double)
      @Serializable
      data class TrainingData(val x: Double, val weight: Double = 1.0)

      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val totalWeight = data.sumOf { it.weight }
        return ModelState(state.weights, totalWeight)
      }
    """.trimIndent()

    val initialState = ModelState(weights = listOf(1.0), bias = 0.0)
    // 'weight' field is present with custom values
    val trainingData = sequenceOf(
      DatasetRecord(mapOf("x" to 1.0, "weight" to 2.0)),
      DatasetRecord(mapOf("x" to 2.0, "weight" to 3.0))
    )

    val context = createContext(initialState, script, mapOf("data" to trainingData))
    val engine = KotlinAgentEngine()
    engine.federate(context)

    val result = ProtoBuf.decodeFromByteArray(ModelState.serializer(), context.output.toFile().readBytes())
    assertEquals(5.0, result.bias) // 2.0 + 3.0 = 5.0
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `required field missing throws error with suggestions`() = runBlocking {
    val script = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class ModelState(val weights: List<Double>, val bias: Double)
      @Serializable
      data class TrainingData(val features: List<Double>, val label: Double)

      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        // Force materialization to trigger validation
        val sum = data.sumOf { it.label }
        return ModelState(state.weights, sum)
      }
    """.trimIndent()

    val initialState = ModelState(weights = listOf(1.0), bias = 0.0)
    // Missing required 'label' field, but have 'lable' (typo)
    val trainingData = sequenceOf(
      DatasetRecord(mapOf("features" to listOf(1.0), "lable" to 1.0))
    )

    val context = createContext(initialState, script, mapOf("data" to trainingData))
    val engine = KotlinAgentEngine()

    val exception = assertFailsWith<Exception> {
      engine.federate(context)
    }

    // Find error message in a cause chain
    var message = exception.message
    var cause = exception.cause
    while (cause != null && message?.contains("label") != true) {
      message = cause.message
      cause = cause.cause
    }

    assertEquals(message?.contains("label"), true, "Should mention missing field 'label'")
    assertEquals(message?.contains("lable"), true, "Should suggest similar field 'lable'")
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `type mismatch throws detailed error`() = runBlocking {
    val script = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class ModelState(val weights: List<Double>, val bias: Double)
      @Serializable
      data class TrainingData(val x: Double, val label: String)

      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        // Force materialization to trigger validation
        val first = data.first()
        return ModelState(state.weights, first.x)
      }
    """.trimIndent()

    val initialState = ModelState(weights = listOf(1.0), bias = 0.0)
    // 'label' should be String but providing Double
    val trainingData = sequenceOf(
      DatasetRecord(mapOf("x" to 1.0, "label" to 123.0))
    )

    val context = createContext(initialState, script, mapOf("data" to trainingData))
    val engine = KotlinAgentEngine()

    val exception = assertFailsWith<Exception> {
      engine.federate(context)
    }

    // Find error message in a cause chain
    var message = exception.message
    var cause = exception.cause
    while (cause != null && message?.contains("label") != true) {
      message = cause.message
      cause = cause.cause
    }

    assertEquals(message?.contains("label"), true, "Should mention field 'label'")
    assertTrue(
      message?.contains("String") == true || message?.contains("Double") == true,
      "Should mention type mismatch"
    )
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `collection type compatibility - ArrayList as List`() = runBlocking {
    val script = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class ModelState(val weights: List<Double>, val bias: Double)
      @Serializable
      data class TrainingData(val features: List<Double>)

      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val firstFeatures = data.first().features
        return ModelState(firstFeatures, state.bias)
      }
    """.trimIndent()

    val initialState = ModelState(weights = listOf(1.0), bias = 0.0)
    // Using ArrayList, which should be compatible with List<Double>
    val trainingData = sequenceOf(
      DatasetRecord(mapOf("features" to arrayListOf(2.0, 3.0)))
    )

    val context = createContext(initialState, script, mapOf("data" to trainingData))
    val engine = KotlinAgentEngine()
    engine.federate(context)

    val result = ProtoBuf.decodeFromByteArray(ModelState.serializer(), context.output.toFile().readBytes())
    assertEquals(listOf(2.0, 3.0), result.weights)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `extra fields in dataset are ignored`() = runBlocking {
    val script = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class ModelState(val weights: List<Double>, val bias: Double)
      @Serializable
      data class TrainingData(val x: Double)

      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val sum = data.sumOf { it.x }
        return ModelState(state.weights, sum)
      }
    """.trimIndent()

    val initialState = ModelState(weights = listOf(1.0), bias = 0.0)
    // Dataset has extra fields 'y' and 'z,' which should be ignored
    val trainingData = sequenceOf(
      DatasetRecord(mapOf("x" to 1.0, "y" to 999.0, "z" to "ignored")),
      DatasetRecord(mapOf("x" to 2.0, "y" to 888.0, "z" to "also ignored"))
    )

    val context = createContext(initialState, script, mapOf("data" to trainingData))
    val engine = KotlinAgentEngine()
    engine.federate(context)

    val result = ProtoBuf.decodeFromByteArray(ModelState.serializer(), context.output.toFile().readBytes())
    assertEquals(3.0, result.bias) // 1.0 + 2.0 = 3.0
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `multiple optional fields with mixed presence`() = runBlocking {
    val script = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class ModelState(val weights: List<Double>, val bias: Double)
      @Serializable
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
    """.trimIndent()

    val initialState = ModelState(weights = listOf(1.0), bias = 0.0)
    // First record: all optional fields present
    // Second record: some optional fields missing
    // Third record: all optional fields missing
    val trainingData = sequenceOf(
      DatasetRecord(mapOf("x" to 1.0, "w1" to 10.0, "w2" to 20.0, "w3" to 30.0)),
      DatasetRecord(mapOf("x" to 2.0, "w1" to 5.0)),
      DatasetRecord(mapOf("x" to 3.0))
    )

    val context = createContext(initialState, script, mapOf("data" to trainingData))
    val engine = KotlinAgentEngine()
    engine.federate(context)

    val result = ProtoBuf.decodeFromByteArray(ModelState.serializer(), context.output.toFile().readBytes())
    // (10+20+30) + (5+2+3) + (1+2+3) = 60 + 10 + 6 = 76
    assertEquals(76.0, result.bias)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `empty dataset`() = runBlocking {
    val script = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class ModelState(val weights: List<Double>, val bias: Double)
      @Serializable
      data class TrainingData(val x: Double)

      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val count = data.count()
        return ModelState(state.weights, count.toDouble())
      }
    """.trimIndent()

    val initialState = ModelState(weights = listOf(1.0, 2.0), bias = 5.0)
    val trainingData = emptySequence<DatasetRecord>()

    val context = createContext(initialState, script, mapOf("data" to trainingData))
    val engine = KotlinAgentEngine()
    engine.federate(context)

    val result = ProtoBuf.decodeFromByteArray(ModelState.serializer(), context.output.toFile().readBytes())
    assertEquals(0.0, result.bias)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `primitive type compatibility`() = runBlocking {
    val script = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class ModelState(val weights: List<Double>, val bias: Double)
      @Serializable
      data class TrainingData(
        val intVal: Int,
        val longVal: Long,
        val floatVal: Float,
        val boolVal: Boolean
      )

      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val first = data.first()
        val sum = first.intVal + first.longVal + first.floatVal
        return ModelState(state.weights, sum.toDouble())
      }
    """.trimIndent()

    val initialState = ModelState(weights = listOf(1.0), bias = 0.0)
    val trainingData = sequenceOf(
      DatasetRecord(
        mapOf(
          "intVal" to 10,
          "longVal" to 20L,
          "floatVal" to 30.5f,
          "boolVal" to true
        )
      )
    )

    val context = createContext(initialState, script, mapOf("data" to trainingData))
    val engine = KotlinAgentEngine()
    engine.federate(context)

    val result = ProtoBuf.decodeFromByteArray(ModelState.serializer(), context.output.toFile().readBytes())
    assertEquals(60.5, result.bias)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `multiple datasets with different schemas`() = runBlocking {
    val script = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class ModelState(val weights: List<Double>, val bias: Double)
      @Serializable
      data class TrainingData(val x: Double, val y: Double)
      @Serializable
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
    """.trimIndent()

    val initialState = ModelState(weights = listOf(1.0, 2.0), bias = 0.0)
    val trainingData = sequenceOf(
      DatasetRecord(mapOf("x" to 1.0, "y" to 2.0)),
      DatasetRecord(mapOf("x" to 3.0, "y" to 4.0)),
      DatasetRecord(mapOf("x" to 5.0, "y" to 6.0))
    )
    val validationData = sequenceOf(
      DatasetRecord(mapOf("feature" to 10.0, "label" to 20.0)),
      DatasetRecord(mapOf("feature" to 30.0, "label" to 40.0))
    )

    val context = createContext(
      initialState,
      script,
      mapOf("training" to trainingData, "validation" to validationData)
    )
    val engine = KotlinAgentEngine()
    engine.federate(context)

    val result = ProtoBuf.decodeFromByteArray(ModelState.serializer(), context.output.toFile().readBytes())
    assertEquals(5.0, result.bias) // 3 trainings + 2 validation
  }
}
