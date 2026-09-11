package org.jetbrains.ifed.engine.factory.sandbox.server

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.InitEngineContext
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironmentFactory
import org.jetbrains.ifed.engine.api.server.ServerEngine
import org.jetbrains.ifed.engine.kotlin.common.ParsedPlan
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.*
import org.junit.jupiter.api.TestInstance.Lifecycle
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.readBytes
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

@TestInstance(Lifecycle.PER_CLASS)
@Tag("sandbox")
class SandboxServerEngineTest {
  private lateinit var factory: SandboxServerEngineFactory
  private lateinit var engine: ServerEngine

  @BeforeAll
  fun setUp() {
    val config = SandboxServerEngineConfig(
      pool = WorkerPoolConfig(
        workerCount = 2,
        idleTimeout = Duration.ofSeconds(5)
      ),
      isolation = IsolationConfig(
        memoryLimitMb = 512,
        cpuLimit = 1,
      ),
      envFactory = NoopTaskEnvironmentFactory,
    )

    factory = SandboxServerEngineFactory(config)
    runBlocking { factory.start() }
    engine = factory.create(ExecutionEngineType.KOTLIN)
  }

  @AfterAll
  fun tearDown() {
    factory.close()
  }

  private fun parseState(plan: Path, state: Path): String {
    val plan1 = ParsedPlan(plan)
    return plan1.serverState(state.readBytes())
  }

  @Test
  fun startsWorkerProcessAndExecutesCommand(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
    val planCode = "fun init() = 42"
    val planPath = compile(planCode, tempDir.toFile())
    val serverStatePath = tempDir.resolve("server_state.bin")

    engine.init(InitEngineContext(planPath = planPath.toString(), serverStatePath = serverStatePath.toString(), agentPlanPath = planPath.toString(), taskId = "test-task"))
    assertEquals("42", parseState(planPath, serverStatePath))
  }

  @Test
  fun multipleConcurrentCommands(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
    val planPath1 = compile("fun init() = 1", tempDir.toFile())
    val serverStatePath1 = tempDir.resolve("server_state1.bin")
    val planPath2 = compile("fun init() = 2", tempDir.toFile())
    val serverStatePath2 = tempDir.resolve("server_state2.bin")

    listOf(
      async { engine.init(InitEngineContext(planPath1.toString(), serverStatePath1.toString(), planPath1.toString(), taskId = "test-task")) },
      async { engine.init(InitEngineContext(planPath2.toString(), serverStatePath2.toString(), planPath2.toString(), taskId = "test-task")) }
    ).awaitAll()

    assertEquals("1", parseState(planPath1, serverStatePath1))
    assertEquals("2", parseState(planPath2, serverStatePath2))
  }

  @Test
  fun workerPoolReusesWorkers(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
    repeat(3) { index ->
      val planCode = "fun init() = $index"
      val planPath = compile(planCode, tempDir.toFile())
      val serverStatePath = tempDir.resolve("server_state_$index.bin")

      // constant taskId across the loop so the pool reuses (not recycles) the warm worker
      engine.init(InitEngineContext(planPath.toString(), serverStatePath.toString(), planPath.toString(), taskId = "test-task"))
      assertEquals("$index", parseState(planPath, serverStatePath))
    }
  }

  @Test
  fun crossTaskRecyclesRealWorkerProcessAndStillExecutes(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
    // workerCount=1 forces a cross-task acquire to recycle the single worker's PROCESS (stop -> start
    // on the same runtime) rather than spin up a second — exercises ProcessWorkerRuntime restart.
    val localConfig = SandboxServerEngineConfig(
      pool = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofSeconds(30)),
      isolation = IsolationConfig(memoryLimitMb = 512, cpuLimit = 1),
      envFactory = NoopTaskEnvironmentFactory,
    )
    val localFactory = SandboxServerEngineFactory(localConfig)
    localFactory.start()
    try {
      val localEngine = localFactory.create(ExecutionEngineType.KOTLIN)
      val planPath = compile("fun init() = 7", tempDir.toFile())
      val s1 = tempDir.resolve("s1.bin")
      val s2 = tempDir.resolve("s2.bin")
      localEngine.init(InitEngineContext(planPath.toString(), s1.toString(), planPath.toString(), taskId = "task-A"))
      // Different task recycles the worker process; the restarted runtime must become ready and execute.
      localEngine.init(InitEngineContext(planPath.toString(), s2.toString(), planPath.toString(), taskId = "task-B"))
      assertEquals("7", parseState(planPath, s1))
      assertEquals("7", parseState(planPath, s2))
    } finally {
      localFactory.close()
    }
  }

  @Test
  fun factoryCloseStopsWorkerProcesses(@TempDir tempDir: Path) = runTest(timeout = 60.seconds) {
    val localConfig = SandboxServerEngineConfig(
      pool = WorkerPoolConfig(workerCount = 2, idleTimeout = Duration.ofSeconds(5)),
      isolation = IsolationConfig(memoryLimitMb = 512, cpuLimit = 1),
      envFactory = NoopTaskEnvironmentFactory,
    )
    val localFactory = SandboxServerEngineFactory(localConfig)
    localFactory.start()
    val localEngine = localFactory.create(ExecutionEngineType.KOTLIN)

    val planCode = "fun init() = 100"
    val planPath = compile(planCode, tempDir.toFile())
    val serverStatePath = tempDir.resolve("server_state.bin")

    localEngine.init(InitEngineContext(planPath.toString(), serverStatePath.toString(), planPath.toString(), taskId = "test-task"))
    assertEquals("100", parseState(planPath, serverStatePath))

    localFactory.close()

    val newServerStatePath = tempDir.resolve("server_state2.bin")
    assertThrows<ClosedReceiveChannelException> {
      localEngine.init(InitEngineContext(planPath.toString(), newServerStatePath.toString(), planPath.toString(), taskId = "test-task"))
    }
  }
}
