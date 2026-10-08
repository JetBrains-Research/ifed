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
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestInstance.Lifecycle
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

@TestInstance(Lifecycle.PER_CLASS)
@Tag("sandbox")
class SandboxAgentEngineDiagnosticTest {

  private lateinit var tmpDir: Path
  private lateinit var factory: SandboxAgentEngineFactory
  private lateinit var diagDatasetName: String
  private lateinit var diagDatasetVersion: String
  private var bridgeAvailable = false

  @BeforeAll
  fun setUp() = runBlocking {
    tmpDir = Files.createTempDirectory("ifed-diag-test-")
    val datasetDir = tmpDir.resolve("datasets").also { Files.createDirectories(it) }
    val depsDir = tmpDir.resolve("deps").also { Files.createDirectories(it) }
    val libDir = tmpDir.resolve("lib").also { Files.createDirectories(it) }

    val readablePaths = mutableListOf(datasetDir, depsDir, libDir)

    // Link native bridge into deps if available
    val bridgePath = System.getProperty("pytorch.agent.bridge.path")
    if (bridgePath != null) {
      val bridgeSource = Path.of(bridgePath)
      if (bridgeSource.exists()) {
        val bridgeTarget = depsDir.resolve("pytorch-agent-bridge")
        Files.createSymbolicLink(bridgeTarget, bridgeSource)
        // Symlink native libs into libDir for LD_LIBRARY_PATH
        bridgeSource.toFile().listFiles()
          ?.filter { it.extension in listOf("so", "dylib") }
          ?.forEach { lib ->
            val link = libDir.resolve(lib.name)
            if (!link.exists()) Files.createSymbolicLink(link, lib.toPath())
          }
        bridgeAvailable = true
        readablePaths.add(bridgeSource)
      }
    }

    // Write diagnostic dataset records (same as AgentFactory does)
    val datasets = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datasetDir))
    val writer = TypedDatasetWriterImpl(DiagnosticRecord::class, datasets, RetentionPolicy())
    writer.use { it.write(DiagnosticRecord(x = 1, y = 2.0f)) }
    diagDatasetName = "Diag"
    diagDatasetVersion = writer.version

    val preprocCacheDir = tmpDir.resolve("preproc-cache").also { Files.createDirectories(it) }
    val config = SandboxAgentEngineConfig(
      datasetDir = datasetDir.toString(),
      dependencyDir = depsDir,
      libraryDir = libDir,
      pool = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(10)),
      isolation = IsolationConfig(memoryLimitMb = 512, cpuLimit = 1, readablePaths = readablePaths, writablePaths = listOf(preprocCacheDir)),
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
  fun `diagnoseAll returns engine results`() = runTest(timeout = 60.seconds) {
    val response = factory.diagnoseAll(diagDatasetName, diagDatasetVersion)
    assertTrue(response.engines.isNotEmpty())
    val types = response.engines.map { it.engineType }.toSet()
    assertTrue("KOTLIN" in types)
    assertTrue("PYTORCH" in types)
  }

  @Test
  fun `kotlin engine is available`() = runTest(timeout = 60.seconds) {
    val response = factory.diagnoseAll(diagDatasetName, diagDatasetVersion)
    val kotlin = response.engines.first { it.engineType == "KOTLIN" }
    assertTrue(kotlin.available, "Kotlin should be available, error: ${kotlin.error}")
  }

  @Test
  fun `pytorch engine is available with native libs`() = runTest(timeout = 60.seconds) {
    val response = factory.diagnoseAll(diagDatasetName, diagDatasetVersion)
    val pytorch = response.engines.first { it.engineType == "PYTORCH" }
    if (bridgeAvailable) {
      assertTrue(pytorch.available, "PyTorch should be available, error: ${pytorch.error}")
    } else {
      assertTrue(!pytorch.available, "PyTorch should not be available without bridge")
      assertNotNull(pytorch.error)
    }
  }

  @Test
  fun `sandbox memory budgets and enforcement are reported`() = runTest(timeout = 60.seconds) {
    val response = factory.diagnoseAll(diagDatasetName, diagDatasetVersion)
    assertNotNull(response.sandboxHeapMb)
    assertTrue(response.sandboxHeapMb!! > 0)
    assertTrue(response.sandboxHeapMb!! <= 128)
    assertEquals(512, response.sandboxMemoryLimitMb)
    assertEquals(32, response.sandboxDirectMemoryMb)
    assertEquals(64, response.sandboxMaterializationMb)
    assertNotNull(response.sandboxMemoryLimitEnforced)
    if (System.getProperty("os.name").startsWith("Mac")) assertEquals(false, response.sandboxMemoryLimitEnforced)
  }

  @Test
  fun `diagnoseAll can be called multiple times`() = runTest(timeout = 120.seconds) {
    repeat(2) {
      val response = factory.diagnoseAll(diagDatasetName, diagDatasetVersion)
      val kotlin = response.engines.first { it.engineType == "KOTLIN" }
      assertTrue(kotlin.available)
    }
  }
}
