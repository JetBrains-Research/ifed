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

@Serializable
data class TestModelState(val weights: List<Double>, val bias: Double)

class BytecodePlanTest {
  @TempDir
  lateinit var tempDir: File

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `compiled JAR plan executes federate function`() = runBlocking {
    // Kotlin source code to compile
    val kotlinSource = """
      data class TestModelState(val weights: List<Double>, val bias: Double)
      data class TrainingData(val x: Double, val y: Double)

      fun federate(state: TestModelState, data: Sequence<TrainingData>): TestModelState {
        val sum = data.sumOf { it.x + it.y }
        return TestModelState(state.weights, state.bias + sum)
      }
    """

    // Write source to temporary file
    val sourceFile = tempDir.resolve("Plan.kt")
    sourceFile.writeText(kotlinSource)

    // Compile to JAR using kotlinc
    val outputJar = tempDir.resolve("plan.jar")
    val compileProcess = ProcessBuilder(
      "kotlinc",
      sourceFile.absolutePath,
      "-d", outputJar.absolutePath,
      "-cp", System.getProperty("java.class.path")
    )
      .directory(tempDir)
      .redirectErrorStream(true)
      .start()

    val compileOutput = compileProcess.inputStream.bufferedReader().readText()
    val exitCode = compileProcess.waitFor()

    if (exitCode != 0) {
      throw IllegalStateException("Compilation failed with exit code $exitCode:\n$compileOutput")
    }

    // Verify JAR was created
    if (!outputJar.exists()) {
      throw IllegalStateException("JAR file was not created")
    }

    // Read compiled JAR as plan
    val compiledPlan = ByteString(outputJar.readBytes())

    // Prepare test data
    val initialState = TestModelState(weights = listOf(1.0, 2.0), bias = 0.0)
    val trainingData = sequenceOf(
      DatasetRecord(mapOf("x" to 1.0, "y" to 2.0)), // sum = 3.0
      DatasetRecord(mapOf("x" to 3.0, "y" to 4.0))  // sum = 7.0
    )

    val inputFile = tempDir.resolve("input-${System.nanoTime()}.bin")
    val outputFile = tempDir.resolve("output-${System.nanoTime()}.bin")

    inputFile.createNewFile()
    inputFile.writeBytes(ProtoBuf.encodeToByteArray(TestModelState.serializer(), initialState))

    // Execute with compiled plan
    val context = FederateContext(
      plan = compiledPlan,
      input = inputFile.toPath(),
      output = outputFile.toPath(),
      datasets = mapOf("data" to trainingData)
    )

    val engine = KotlinAgentEngine()
    engine.federate(context)

    // Verify results
    val result = ProtoBuf.decodeFromByteArray(TestModelState.serializer(), outputFile.readBytes())
    assertEquals(listOf(1.0, 2.0), result.weights)
    assertEquals(10.0, result.bias) // 0.0 + (1+2) + (3+4) = 10.0
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `rejects non-JAR format`() {
    // Test with script-like content
    val scriptBytes = ByteString("fun test() {}".toByteArray())

    assertFailsWith<IllegalArgumentException> {
      PlanLoader(scriptBytes)
    }

    // Test with class file
    val classBytes = ByteString(
      byteArrayOf(
        0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte(),
        0x00, 0x00, 0x00, 0x34
      )
    )

    assertFailsWith<IllegalArgumentException> {
      PlanLoader(classBytes)
    }
  }
}
