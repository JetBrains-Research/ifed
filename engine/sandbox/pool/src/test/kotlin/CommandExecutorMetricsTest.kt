package org.jetbrains.ifed.engine.sandbox.pool

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironment
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntime
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.worker.CoreWorkerRuntime
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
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

// Context carrying only the metrics output path (worker-side path after target() mapping).
@Serializable
private data class MetricsContext(val metricsPath: String = "")

// Service that writes a fixed JSON blob to the metrics path inside the worker output dir.
private class MetricsWritingService(private val json: String) :
    SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
    @OptIn(ExperimentalSerializationApi::class)
    override suspend fun execute(request: ExecuteRequest): ExecuteResponse {
        val ctx = ProtoBuf.decodeFromByteArray(MetricsContext.serializer(), request.payload.toByteArray())
        Files.writeString(Path.of(ctx.metricsPath), json)
        return ExecuteResponse.getDefaultInstance()
    }
}

// Service that does NOT write the metrics file — simulates a Kotlin/non-PyTorch phase.
private class NoMetricsWritingService : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
    override suspend fun execute(request: ExecuteRequest): ExecuteResponse =
        ExecuteResponse.getDefaultInstance()
}

class CommandExecutorMetricsTest {

    private fun makePool(
        workerId: String,
        service: SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase,
    ): WorkerPool {
        val workerPaths = WorkerPaths(workerId)
        val factory = object : WorkerRuntimeFactory {
            override fun create(): WorkerRuntime {
                Files.createDirectories(workerPaths.socketDir)
                return CoreWorkerRuntime(workerPaths.socketPath, workerId, service)
            }
        }
        return WorkerPool(WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(5)), factory)
    }

    // Metrics file written by the worker is copied back to the host path via CommandExecutor.done().
    @Test
    fun metricsFileWrittenByWorkerIsCopiedToHostPath(@TempDir tempDir: Path) = runTest {
        val hostMetricsPath = tempDir.resolve("aggregate.metrics.json")
        assertFalse(hostMetricsPath.exists(), "precondition: host path must not exist")

        val expectedJson = """{"loss":0.42,"accuracy":0.9}"""
        val pool = makePool("cmt-present", MetricsWritingService(expectedJson))
        try {
            pool.start()
            val executor = CommandExecutor(pool, ExecutionEngineType.KOTLIN)
            executor.run(CommandType.CT_AGGREGATE, NoopTaskEnvironment) { tx ->
                MetricsContext(metricsPath = tx.target(hostMetricsPath.toString()))
            }

            assertTrue(hostMetricsPath.exists(), "metrics file must be copied to host path")
            assertEquals(expectedJson, hostMetricsPath.readText())
        } finally {
            pool.close()
            WorkerPaths("cmt-present").workDir.toFile().deleteRecursively()
        }
    }

    // When the worker writes no metrics file, CommandExecutor.done() skips the absent file and no error occurs.
    @Test
    fun absentMetricsFileIsToleratedHostPathRemainsAbsent(@TempDir tempDir: Path) = runTest {
        val hostMetricsPath = tempDir.resolve("prepare.metrics.json")

        val pool = makePool("cmt-absent", NoMetricsWritingService())
        try {
            pool.start()
            val executor = CommandExecutor(pool, ExecutionEngineType.KOTLIN)
            // must not throw even though the worker writes nothing to the mapped target
            executor.run(CommandType.CT_PREPARE, NoopTaskEnvironment) { tx ->
                MetricsContext(metricsPath = tx.target(hostMetricsPath.toString()))
            }

            assertFalse(hostMetricsPath.exists(), "host path must remain absent when worker writes no metrics")
        } finally {
            pool.close()
            WorkerPaths("cmt-absent").workDir.toFile().deleteRecursively()
        }
    }

    // Prepare writes metrics; finalize does not — only the prepare file is copied back.
    @Test
    fun mixedPhasesOnlyWrittenMetricsFilesAreCopiedBack(@TempDir tempDir: Path) = runTest {
        val preparePath = tempDir.resolve("prepare.metrics.json")
        val finalizePath = tempDir.resolve("finalize.metrics.json")

        val json = """{"loss":1.0}"""

        val pool = makePool("cmt-mixed", MetricsWritingService(json))
        try {
            pool.start()
            val executor = CommandExecutor(pool, ExecutionEngineType.KOTLIN)
            // prepare: worker writes metrics
            executor.run(CommandType.CT_PREPARE, NoopTaskEnvironment) { tx ->
                MetricsContext(metricsPath = tx.target(preparePath.toString()))
            }
            assertTrue(preparePath.exists(), "prepare metrics must be copied back")
        } finally {
            pool.close()
            WorkerPaths("cmt-mixed").workDir.toFile().deleteRecursively()
        }

        val pool2 = makePool("cmt-mixed2", NoMetricsWritingService())
        try {
            pool2.start()
            val executor2 = CommandExecutor(pool2, ExecutionEngineType.KOTLIN)
            // finalize: worker writes nothing — absent file must not error
            executor2.run(CommandType.CT_FINALIZE, NoopTaskEnvironment) { tx ->
                MetricsContext(metricsPath = tx.target(finalizePath.toString()))
            }
            assertFalse(finalizePath.exists(), "finalize metrics must remain absent")
        } finally {
            pool2.close()
            WorkerPaths("cmt-mixed2").workDir.toFile().deleteRecursively()
        }
    }
}
