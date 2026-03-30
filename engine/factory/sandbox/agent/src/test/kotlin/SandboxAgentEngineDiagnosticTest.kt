package org.jetbrains.ifed.engine.factory.sandbox.agent

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.dataset.common.TypedDatasetWriterImpl
import org.jetbrains.ifed.engine.api.agent.DiagnosticRecord
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestInstance.Lifecycle
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@TestInstance(Lifecycle.PER_CLASS)
class SandboxAgentEngineDiagnosticTest {

    private lateinit var tmpDir: Path
    private lateinit var factory: SandboxAgentEngineFactory
    private lateinit var diagDatasetName: String
    private lateinit var diagDatasetVersion: String

    @BeforeAll
    fun setUp() = runBlocking {
        tmpDir = Files.createTempDirectory("ifed-diag-test-")
        val datasetDir = tmpDir.resolve("datasets").also { Files.createDirectories(it) }
        val depsDir = tmpDir.resolve("deps").also { Files.createDirectories(it) }
        val libDir = tmpDir.resolve("lib").also { Files.createDirectories(it) }

        // Write diagnostic dataset records (same as AgentFactory does)
        val datasets = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datasetDir))
        val writer = TypedDatasetWriterImpl(DiagnosticRecord::class, datasets, RetentionPolicy())
        writer.use { it.write(DiagnosticRecord(x = 1, y = 2.0f)) }
        diagDatasetName = "diag"
        diagDatasetVersion = writer.version

        val config = SandboxAgentEngineConfig(
            datasetDir = datasetDir.toString(),
            dependencyDir = depsDir,
            libraryDir = libDir,
            pool = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(10)),
            isolation = IsolationConfig(memoryLimitMb = 512, cpuLimit = 1, readablePaths = listOf(datasetDir, depsDir, libDir)),
        )
        factory = SandboxAgentEngineFactory(config)
        factory.start()
    }

    @AfterAll
    @OptIn(ExperimentalPathApi::class)
    fun tearDown() {
        factory.close()
        if (::tmpDir.isInitialized) tmpDir.deleteRecursively()
    }

    @Test
    fun `diagnoseAll returns engine results`() = runTest(timeout = 30.seconds) {
        val response = factory.diagnoseAll(diagDatasetName, diagDatasetVersion)
        assertTrue(response.engines.isNotEmpty())
        val types = response.engines.map { it.engineType }.toSet()
        assertTrue("KOTLIN" in types)
        assertTrue("PYTORCH" in types)
    }

    @Test
    fun `kotlin engine is available`() = runTest(timeout = 30.seconds) {
        val response = factory.diagnoseAll(diagDatasetName, diagDatasetVersion)
        val kotlin = response.engines.first { it.engineType == "KOTLIN" }
        assertTrue(kotlin.available, "Kotlin should be available, error: ${kotlin.error}")
    }

    @Test
    fun `pytorch engine is not available without native libs`() = runTest(timeout = 30.seconds) {
        val response = factory.diagnoseAll(diagDatasetName, diagDatasetVersion)
        val pytorch = response.engines.first { it.engineType == "PYTORCH" }
        assertEquals(false, pytorch.available)
        assertNotNull(pytorch.error)
    }

    @Test
    fun `sandboxHeapMb is reported`() = runTest(timeout = 30.seconds) {
        val response = factory.diagnoseAll(diagDatasetName, diagDatasetVersion)
        assertNotNull(response.sandboxHeapMb)
        assertTrue(response.sandboxHeapMb!! > 0)
    }

    @Test
    fun `diagnoseAll can be called multiple times`() = runTest(timeout = 60.seconds) {
        repeat(2) {
            val response = factory.diagnoseAll(diagDatasetName, diagDatasetVersion)
            val kotlin = response.engines.first { it.engineType == "KOTLIN" }
            assertTrue(kotlin.available)
        }
    }
}
