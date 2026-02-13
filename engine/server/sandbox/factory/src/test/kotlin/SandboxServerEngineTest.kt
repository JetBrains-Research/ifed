package org.jetbrains.ifed.engine.server.sandbox.factory

import JaredWorkerRuntimeConfig
import WorkerPoolConfig
import com.google.common.io.MoreFiles
import com.google.common.io.RecursiveDeleteOption
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.server.api.InitEngineContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.exists
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class SandboxServerEngineTest {

  @Test
  fun startsWorkerProcessAndExecutesCommand(@TempDir tempDir: Path) = runTest(timeout = 30.seconds) {
    // Use /tmp to avoid Unix domain socket path length limits (103-108 chars)
    val sandboxDir = Path.of("/tmp/ifed-test-${System.currentTimeMillis()}")
    Files.createDirectories(sandboxDir)
    try {

      val config = SandboxServerEngineConfig(
        runtime = JaredWorkerRuntimeConfig(
          jarPath = findWorkerJar(),
          baseDir = sandboxDir,
          tffBatchSize = 1
        ),
        pool = WorkerPoolConfig(
          poolSize = 2,
          idleTimeout = Duration.ofSeconds(5)
        )
      )

      SandboxServerEngineFactory(config).use { factory ->
        factory.start()
        val engine = factory.create(ExecutionEngineType.KOTLIN)

        val planPath = tempDir.resolve("plan.bin").toString()
        val serverStatePath = tempDir.resolve("server_state.bin").toString()
        Files.writeString(Path.of(planPath), "test plan data")

        engine.init(InitEngineContext(planPath = planPath, serverStatePath = serverStatePath))

        assertTrue(Path.of(serverStatePath).exists(), "Server state file should be created")
      }
    } finally {
      MoreFiles.deleteRecursively(sandboxDir, RecursiveDeleteOption.ALLOW_INSECURE)
    }
  }

  @Test
  fun multipleEngineTypes(@TempDir tempDir: Path) = runTest(timeout = 30.seconds) {
    val sandboxDir = Path.of("/tmp/ifed-test-${System.currentTimeMillis()}")
    Files.createDirectories(sandboxDir)
    try {

      val config = SandboxServerEngineConfig(
        runtime = JaredWorkerRuntimeConfig(
          jarPath = findWorkerJar(),
          baseDir = sandboxDir,
          tffBatchSize = 1
        ),
        pool = WorkerPoolConfig(
          poolSize = 2,
          idleTimeout = Duration.ofSeconds(5)
        )
      )

      SandboxServerEngineFactory(config).use { factory ->
        factory.start()

        // Test KOTLIN engine
        val kotlinEngine = factory.create(ExecutionEngineType.KOTLIN)
        val planPath1 = tempDir.resolve("plan1.bin").toString()
        val serverStatePath1 = tempDir.resolve("server_state1.bin").toString()
        Files.writeString(Path.of(planPath1), "kotlin plan")

        kotlinEngine.init(InitEngineContext(planPath = planPath1, serverStatePath = serverStatePath1))
        assertTrue(Path.of(serverStatePath1).exists())

        // Test TFF engine
        val tffEngine = factory.create(ExecutionEngineType.TFF)
        val planPath2 = tempDir.resolve("plan2.bin").toString()
        val serverStatePath2 = tempDir.resolve("server_state2.bin").toString()
        Files.writeString(Path.of(planPath2), "tff plan")

        tffEngine.init(InitEngineContext(planPath = planPath2, serverStatePath = serverStatePath2))
        assertTrue(Path.of(serverStatePath2).exists())
      }
    } finally {
      MoreFiles.deleteRecursively(sandboxDir, RecursiveDeleteOption.ALLOW_INSECURE)
    }
  }

  @Test
  fun workerPoolReusesWorkers(@TempDir tempDir: Path) = runTest(timeout = 30.seconds) {
    val sandboxDir = Path.of("/tmp/ifed-test-${System.currentTimeMillis()}")
    Files.createDirectories(sandboxDir)
    try {

      val config = SandboxServerEngineConfig(
        runtime = JaredWorkerRuntimeConfig(
          jarPath = findWorkerJar(),
          baseDir = sandboxDir,
          tffBatchSize = 1
        ),
        pool = WorkerPoolConfig(
          poolSize = 1, // Single worker to test reuse
          idleTimeout = Duration.ofSeconds(10)
        )
      )

      SandboxServerEngineFactory(config).use { factory ->
        factory.start()
        val engine = factory.create(ExecutionEngineType.KOTLIN)

        // Execute multiple commands that should reuse the same worker
        repeat(3) { index ->
          val planPath = tempDir.resolve("plan_$index.bin").toString()
          val serverStatePath = tempDir.resolve("server_state_$index.bin").toString()
          Files.writeString(Path.of(planPath), "plan $index")

          engine.init(InitEngineContext(planPath = planPath, serverStatePath = serverStatePath))
          assertTrue(Path.of(serverStatePath).exists())
        }
      }
    } finally {
      MoreFiles.deleteRecursively(sandboxDir, RecursiveDeleteOption.ALLOW_INSECURE)
    }
  }

  private fun findWorkerJar(): Path {
    // Find project root by looking for settings.gradle.kts
    var current = Path.of("").toAbsolutePath()
    while (!current.resolve("settings.gradle.kts").exists() && current.parent != null) {
      current = current.parent
    }
    val jarPath = current.resolve("engine/sandbox/worker/build/libs/engine-sandbox-worker-1.0.0-all.jar")
    if (!jarPath.exists()) {
      throw IllegalStateException(
        "Worker JAR not found at $jarPath. " +
          "Please build it first with: ./gradlew :engine:sandbox:worker:shadowJar"
      )
    }
    return jarPath
  }
}
