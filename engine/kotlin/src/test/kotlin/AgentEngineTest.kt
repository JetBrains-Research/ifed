package org.jetbrains.ifed.engine.kotlin

import kotlinx.coroutines.runBlocking
import kotlinx.io.bytestring.ByteString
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
  @Test
  fun testFederate() = runBlocking {
    val initialState = ModelState(weights = listOf(0.5, 0.5), bias = 0.0)
    val trainingData = sequenceOf(
      DatasetRecord(mapOf("features" to listOf(1.0, 2.0), "label" to 3.0, "extra" to 1)),
      DatasetRecord(mapOf("features" to listOf(2.0, 3.0), "label" to 5.0, "extra" to 2)),
      DatasetRecord(mapOf("features" to listOf(3.0, 4.0), "label" to 7.0, "extra" to 3))
    )

    val datasets = mapOf("data" to trainingData)
    val task = this::class.java.classLoader.getResource("task.kts")!!.readText()
    val context = FederateContext(
      plan = ByteString(task.toByteArray()),
      input = tempDir.resolve("input.bin").toPath(),
      output = tempDir.resolve("output.bin").toPath(),
      datasets = datasets
    )

    context.input.toFile().also {
      it.createNewFile()
      it.writeBytes(ProtoBuf.encodeToByteArray(ModelState.serializer(), initialState))
    }

    val engine = KotlinAgentEngine()
    engine.federate(context)
    val outputFile = context.output.toFile()
    val result = ProtoBuf.decodeFromByteArray(ModelState.serializer(), outputFile.readBytes())
    assertTrue(outputFile.exists(), "Output file should exist")
    assertTrue(outputFile.length() > 0, "Output file should not be empty")
    assertEquals(2, result.weights.size, "Should have 2 weights")
    assertEquals(initialState.weights.size, result.weights.size, "Weight count should match")
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun testOptionalFieldsWithDefaults() = runBlocking {
    val initialState = ModelState(weights = listOf(0.5, 0.5), bias = 0.0)
    val inputFile = tempDir.resolve("input.bin").also {
      it.createNewFile()
      it.writeBytes(ProtoBuf.encodeToByteArray(ModelState.serializer(), initialState))
    }

    val outputFile = tempDir.resolve("output.bin")

    // Create a script with a data class that has default values
    val taskWithDefaults = """
      data class ModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(
        val features: List<Double>,
        val label: Double,
        val weight: Double = 1.0  // Optional field with default value
      )

      fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
        val dataList = data.toList()
        if (dataList.isEmpty()) return state

        val learningRate = 0.01
        val newWeights = state.weights.mapIndexed { i, w ->
          val gradient = dataList.sumOf { sample ->
            val prediction = state.weights.zip(sample.features).sumOf { it.first * it.second } + state.bias
            val error = prediction - sample.label
            error * sample.features[i] * sample.weight  // Use the weight field
          } / dataList.size
          w - learningRate * gradient
        }

        val biasGradient = dataList.sumOf { sample ->
          val prediction = state.weights.zip(sample.features).sumOf { it.first * it.second } + state.bias
          (prediction - sample.label) * sample.weight
        } / dataList.size

        val newBias = state.bias - learningRate * biasGradient
        return ModelState(newWeights, newBias)
      }
    """.trimIndent()

    // Dataset WITHOUT the optional 'weight' field
    val trainingData = sequenceOf(
      DatasetRecord(mapOf("features" to listOf(1.0, 2.0), "label" to 3.0)),
      DatasetRecord(mapOf("features" to listOf(2.0, 3.0), "label" to 5.0))
    )

    val datasets = mapOf("data" to trainingData)
    val context = FederateContext(
      plan = ByteString(taskWithDefaults.toByteArray()),
      input = inputFile.toPath(),
      output = outputFile.toPath(),
      datasets = datasets
    )

    val engine = KotlinAgentEngine()
    engine.federate(context)

    val result = ProtoBuf.decodeFromByteArray(ModelState.serializer(), outputFile.readBytes())
    assertTrue(outputFile.exists(), "Output file should exist")
    assertTrue(outputFile.length() > 0, "Output file should not be empty")
    assertEquals(2, result.weights.size, "Should have 2 weights")
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun testRequiredFieldMissingThrowsError() = runBlocking {
    val initialState = ModelState(weights = listOf(0.5, 0.5), bias = 0.0)
    val inputFile = tempDir.resolve("input.bin").also {
      it.createNewFile()
      it.writeBytes(ProtoBuf.encodeToByteArray(ModelState.serializer(), initialState))
    }

    val outputFile = tempDir.resolve("output.bin")

    // Dataset is missing the REQUIRED 'label' field
    val trainingData = sequenceOf(
      DatasetRecord(mapOf("features" to listOf(1.0, 2.0)))  // Missing 'label'
    )

    val datasets = mapOf("data" to trainingData)
    val task = this::class.java.classLoader.getResource("task.kts")!!.readText()
    val context = FederateContext(
      plan = ByteString(task.toByteArray()),
      input = inputFile.toPath(),
      output = outputFile.toPath(),
      datasets = datasets
    )

    val engine = KotlinAgentEngine()

    // Should throw because 'label' is required (no default value)
    val exception = assertFailsWith<Exception> {
      engine.federate(context)
    }

    // Verify the error mentions the missing field
    var cause: Throwable? = exception
    var foundMessage: String? = null
    while (cause != null) {
      if (cause.message?.contains("label") == true && cause.message?.contains("not in dataset") == true) {
        foundMessage = cause.message
        break
      }
      cause = cause.cause
    }

    assertTrue(foundMessage != null, "Should throw error about missing required field 'label'")
  }
}
