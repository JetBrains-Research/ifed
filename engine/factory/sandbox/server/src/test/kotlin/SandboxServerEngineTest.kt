package org.jetbrains.ifed.engine.factory.sandbox.server

import org.jetbrains.ifed.engine.sandbox.pool.SubProcessWorkerRuntimeConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.InitEngineContext
import org.jetbrains.ifed.engine.api.server.ServerEngine
import org.jetbrains.ifed.engine.kotlin.common.ParsedPlan
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class SandboxServerEngineTest {
  /// @note we do not use @TmpDir because it generates too long file paths that are not appropriate for Unix domain sockets
  val workDir: Path = Path.of("/tmp/ifed-test-${System.currentTimeMillis()}")
  lateinit var factory: SandboxServerEngineFactory
  lateinit var engine: ServerEngine

  @BeforeEach
  fun setUp() {
    Files.createDirectories(workDir)

    val config = SandboxServerEngineConfig(
      runtime = SubProcessWorkerRuntimeConfig(
        baseDir = workDir,
      ),
      pool = WorkerPoolConfig(
        workerCount = 2,
        idleTimeout = Duration.ofMillis(500)
      )
    )

    factory = SandboxServerEngineFactory(config)
    runBlocking { factory.start() }
    engine = factory.create(ExecutionEngineType.KOTLIN)
  }

  @OptIn(ExperimentalPathApi::class)
  @AfterEach
  fun tearDown() {
    factory.close()
    workDir.deleteRecursively()
  }

  private fun parseState(plan: Path, state: Path): String {
    val plan1 = ParsedPlan(plan)
    return plan1.serverState(state.readBytes())
  }

  @Test
  fun startsWorkerProcessAndExecutesCommand(@TempDir tempDir: Path) = runTest(timeout = 30.seconds) {
    val planCode = "fun init() = 42"
    val planPath = compile(planCode, tempDir.toFile())
    val serverStatePath = tempDir.resolve("server_state.bin")

    engine.init(InitEngineContext(planPath = planPath.toString(), serverStatePath = serverStatePath.toString()))
    assertEquals("42", parseState(planPath, serverStatePath))
  }

  @Test
  fun multipleConcurrentCommands(@TempDir tempDir: Path) = runTest(timeout = 30.seconds) {
    val planPath1 = compile("fun init() = 1", tempDir.toFile())
    val serverStatePath1 = tempDir.resolve("server_state1.bin")
    val planPath2 = compile("fun init() = 2", tempDir.toFile())
    val serverStatePath2 = tempDir.resolve("server_state2.bin")

    listOf(
      async { engine.init(InitEngineContext(planPath1.toString(), serverStatePath1.toString())) },
      async { engine.init(InitEngineContext(planPath2.toString(), serverStatePath2.toString())) }
    ).awaitAll()

    assertEquals("1", parseState(planPath1, serverStatePath1))
    assertEquals("2", parseState(planPath2, serverStatePath2))
  }

  @Test
  fun workerPoolReusesWorkers(@TempDir tempDir: Path) = runTest(timeout = 30.seconds) {
    repeat(3) { index ->
      val planCode = "fun init() = $index"
      val planPath = compile(planCode, tempDir.toFile())
      val serverStatePath = tempDir.resolve("server_state_$index.bin")

      engine.init(InitEngineContext(planPath.toString(), serverStatePath.toString()))
      assertEquals("$index", parseState(planPath, serverStatePath))
    }
  }

  @Test
  fun factoryCloseStopsWorkerProcesses(@TempDir tempDir: Path) = runTest(timeout = 30.seconds) {
    val planCode = "fun init() = 100"
    val planPath = compile(planCode, tempDir.toFile())
    val serverStatePath = tempDir.resolve("server_state.bin")

    engine.init(InitEngineContext(planPath.toString(), serverStatePath.toString()))
    assertEquals("100", parseState(planPath, serverStatePath))

    val socketDir = factory.dirs.socketDir()
    factory.close()

    assertFalse(
      Files.exists(socketDir),
      "Expected socket directory to be cleaned up after close, but it still exists: $socketDir"
    )

    val newServerStatePath = tempDir.resolve("server_state2.bin")
    assertThrows<ClosedReceiveChannelException> {
      engine.init(InitEngineContext(planPath.toString(), newServerStatePath.toString()))
    }
  }

  @Test
  fun factoryCreateSupportsKotlinAndTffEngineTypes() {
    val kotlinEngine = factory.create(ExecutionEngineType.KOTLIN)
    val tffEngine = factory.create(ExecutionEngineType.TFF)

    assertNotNull(kotlinEngine)
    assertNotNull(tffEngine)
  }

  @Test
  fun factoryCreateThrowsForUnknownEngineType() {
    assertThrows<IllegalArgumentException> {
      factory.create(ExecutionEngineType.UNKNOWN)
    }
  }

  @Test
  fun factoryDoubleStartIsIdempotent() = runTest(timeout = 30.seconds) {
    factory.start()
    val tempDir = Files.createTempDirectory("double-start-test")
    try {
      val planCode = "fun init() = 999"
      val planPath = compile(planCode, tempDir.toFile())
      val serverStatePath = tempDir.resolve("server_state.bin")
      engine.init(InitEngineContext(planPath.toString(), serverStatePath.toString()))
      assertEquals("999", parseState(planPath, serverStatePath))
    } finally {
      @OptIn(ExperimentalPathApi::class)
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun idleTimeoutStopsWorkerProcesses(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
    val planCode = "fun init() = 42"
    val planPath = compile(planCode, tempDir.toFile())
    val serverStatePath = tempDir.resolve("server_state.bin")
    engine.init(InitEngineContext(planPath.toString(), serverStatePath.toString()))

    val socketDir = factory.dirs.socketDir()
    val socketsBefore = socketDir.listDirectoryEntries("*.sock")
    assertTrue(socketsBefore.isNotEmpty())
    Thread.sleep(2000)

    val socketsAfter = socketDir.listDirectoryEntries("*.sock")
    assertTrue(socketsAfter.isEmpty())

    val serverStatePath2 = tempDir.resolve("server_state2.bin")
    engine.init(InitEngineContext(planPath.toString(), serverStatePath2.toString()))
    assertEquals("42", parseState(planPath, serverStatePath2))
  }
}
