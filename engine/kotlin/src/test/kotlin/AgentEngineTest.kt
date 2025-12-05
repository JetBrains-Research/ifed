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
import kotlin.test.assertTrue

@Serializable
data class ModelState(val weights: List<Double>, val bias: Double)

@Serializable
data class TrainingData(val features: List<Double>, val label: Double, val id: Short)

class AgentEngineTest {
  @TempDir
  lateinit var tempDir: File

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun testFederate() = runBlocking {
    val initialState = ModelState(weights = listOf(0.5, 0.5), bias = 0.0)
    val inputFile = tempDir.resolve("input.bin").also {
      it.createNewFile()
      it.writeBytes(ProtoBuf.encodeToByteArray(ModelState.serializer(), initialState))
    }

    val outputFile = tempDir.resolve("output.bin")
    val trainingData = listOf(
      DatasetRecord(mapOf("features" to listOf(1.0, 2.0), "label" to 3.0, "extra" to 1)),
      DatasetRecord(mapOf("features" to listOf(2.0, 3.0), "label" to 5.0, "extra" to 2)),
      DatasetRecord(mapOf("features" to listOf(3.0, 4.0), "label" to 7.0, "extra" to 3))
    ).asSequence()

    val datasets = mapOf("data" to trainingData)
    val task = this::class.java.classLoader.getResource("task.kts")!!.readText()
    val context = FederateContext(
      plan = ByteString(task.toByteArray()),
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
    assertEquals(initialState.weights.size, result.weights.size, "Weight count should match")
  }
}
