package org.jetbrains.ifed.engine.sandbox.pool

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironment
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntime
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.worker.CoreWorkerRuntime
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Serializable
data class TestContext(
  val inputPath: String = "",
  val outputPath: String = ""
)

@Serializable
data class MetricsSinkContext(
  val metricsSinkPath: String? = null
)

class CommandExecutorTest {

  private suspend fun <T> withPool(pool: WorkerPool, block: suspend () -> T): T = pool.use {
    it.start()
    block()
  }

  @Test
  fun transformsPathsAndLinksOutputFile(@TempDir tempDir: Path) = runTest {
    val inputFile = tempDir.resolve("input.txt").also { Files.writeString(it, "input data") }
    val outputFile = tempDir.resolve("output.txt").also { assertFalse(Files.exists(it)) }
    val workerId = "myworker"
    val workerPaths = WorkerPaths(workerId)
    val service = object : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
      @OptIn(ExperimentalSerializationApi::class)
      override suspend fun execute(request: ExecuteRequest): ExecuteResponse {
        val context = ProtoBuf.decodeFromByteArray(TestContext.serializer(), request.payload.toByteArray())
        val inputPath = Path.of(context.inputPath)
        val outputPath = Path.of(context.outputPath)
        Files.writeString(outputPath, "output data")
        assertEquals(workerPaths.inputDir.resolve("input.txt"), inputPath)
        assertEquals(workerPaths.outputDir.resolve("output.txt"), outputPath)
        assertTrue(inputPath.exists())
        assertEquals("input data", inputPath.readText())
        return ExecuteResponse.getDefaultInstance()
      }
    }

    val factory = object : WorkerRuntimeFactory {
      override fun create(): WorkerRuntime {
        Files.createDirectories(workerPaths.socketDir)
        return CoreWorkerRuntime(workerPaths.socketPath, workerId, service)
      }
    }

    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    try {
      withPool(pool) {
        val executor = CommandExecutor(pool, ExecutionEngineType.KOTLIN)
        executor.run(CommandType.CT_INIT, NoopTaskEnvironment, affinityKey = "") {
          TestContext(
            inputPath = it.source(inputFile.toString()),
            outputPath = it.target(outputFile.toString())
          )
        }

        assertTrue(outputFile.exists())
        assertEquals("output data", outputFile.readText())
      }
    } finally {
      workerPaths.workDir.toFile().deleteRecursively()
    }
  }

  @Test
  fun copiesNullableMetricsSinkTargetBackToHost(@TempDir tempDir: Path) = runTest {
    val hostSink = tempDir.resolve("metrics.json").also { assertFalse(Files.exists(it)) }
    val workerId = "sinkworker"
    val workerPaths = WorkerPaths(workerId)
    val service = object : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
      @OptIn(ExperimentalSerializationApi::class)
      override suspend fun execute(request: ExecuteRequest): ExecuteResponse {
        val context = ProtoBuf.decodeFromByteArray(MetricsSinkContext.serializer(), request.payload.toByteArray())
        val guestSink = Path.of(requireNotNull(context.metricsSinkPath))
        assertEquals(workerPaths.outputDir.resolve("metrics.json"), guestSink)
        Files.writeString(guestSink, "{\"schema\":1}")
        return ExecuteResponse.getDefaultInstance()
      }
    }

    val factory = object : WorkerRuntimeFactory {
      override fun create(): WorkerRuntime {
        Files.createDirectories(workerPaths.socketDir)
        return CoreWorkerRuntime(workerPaths.socketPath, workerId, service)
      }
    }

    val config = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(1))
    val pool = WorkerPool(config, factory)
    try {
      withPool(pool) {
        val executor = CommandExecutor(pool, ExecutionEngineType.KOTLIN)
        executor.run(CommandType.CT_AGGREGATE, NoopTaskEnvironment, "test-task") {
          MetricsSinkContext(metricsSinkPath = hostSink.toString().let { path -> it.target(path) })
        }

        assertTrue(hostSink.exists())
        assertEquals("{\"schema\":1}", hostSink.readText())
      }
    } finally {
      workerPaths.workDir.toFile().deleteRecursively()
    }
  }
}
