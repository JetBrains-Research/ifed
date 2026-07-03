import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.InitEngineContext
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironmentFactory
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineConfig
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineFactory
import org.jetbrains.ifed.engine.pytorch.server.PytorchServerRuntimeProbe
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Integration tests verifying the portable libpython resolution path through a real
 * [SandboxServerEngineFactory].
 *
 * Background
 * ----------
 * The libpytorch_bridge dylib is now built with `-undefined dynamic_lookup` (macOS) and
 * `--unresolved-symbols=ignore-in-shared-libs` (Linux). It carries zero baked-in libpython
 * references. Resolution happens at sandbox worker startup time via the IFED_LIBPYTHON_PATH
 * environment variable:
 *
 *   1. [PytorchServerRuntimeProbe.probe] shells out to the venv's python3 interpreter and
 *      returns [org.jetbrains.ifed.engine.pytorch.server.PytorchPythonRuntime].
 *   2. Callers (Simulator.serverSandboxSetup, executor Main.kt) put
 *      `runtime.libpython.toAbsolutePath()` into [SandboxServerEngineConfig.extraEnv] under
 *      key IFED_LIBPYTHON_PATH.
 *   3. [org.jetbrains.ifed.engine.sandbox.pool.ProcessWorkerRuntime] clears the worker
 *      environment to a minimal allowlist then applies extraEnv, so IFED_LIBPYTHON_PATH
 *      reaches the worker.
 *   4. Inside the worker [org.jetbrains.ifed.engine.sandbox.server.service.ServerEngineService.start]
 *      calls `PytorchServerBridge.setup()` with no args; setup() reads IFED_LIBPYTHON_PATH
 *      and calls nativePreloadLibpython, then Py_Initialize succeeds.
 *
 * Regression scenario
 * -------------------
 * Without IFED_LIBPYTHON_PATH the sandbox worker cannot dlopen libpython on macOS (no baked-in
 * load command). The Init phase either segfaults or throws a RuntimeException. These tests are
 * the first automated guard against that regression.
 *
 * Module placement note
 * ---------------------
 * This test lives in driver/server/src/test/kotlin rather than engine/pytorch/server/src/test/kotlin
 * because engine/pytorch/server cannot depend on engine/factory/sandbox/server — that would create
 * a circular dependency (engine/factory/sandbox/server embeds engine/sandbox/server/service, which
 * depends on engine/pytorch/server).
 */
@Tag("pytorch")
class PytorchSandboxEnvVarIntegrationTest {

  private lateinit var factory: SandboxServerEngineFactory

  @BeforeEach
  fun setUp() {
    assumeTrue(
      System.getProperty("pytorch.test.venv") != null,
      "pytorch.test.venv system property not set — skipping sandbox env-var integration tests"
    )
  }

  @AfterEach
  fun tearDown() {
    if (::factory.isInitialized) {
      factory.close()
    }
  }

  // ---------------------------------------------------------------------------
  // Minimal server plan: embeds a server.py whose init(dir) seeds an empty
  // ServerState NamedTuple, matching what PytorchServerEngine.init() expects.
  // ---------------------------------------------------------------------------

  private val minimalServerPy = """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple, Optional

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class AggrState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class ServerState(NamedTuple):
    model_params: Optional[Dict[str, torch.Tensor]]
    round: int

class InterState(NamedTuple):
    round: int

def init(dir) -> ServerState:
    return ServerState(model_params=None, round=0)

def prepare(server_state: ServerState):
    return AgentState(params=server_state.model_params, metrics={}), InterState(round=server_state.round)

def aggregate(agent_states: list[AgentState]) -> AggrState:
    return AggrState(
        params={k: torch.stack([s.params[k] for s in agent_states]).mean(0) for k in agent_states[0].params},
        metrics={},
    )

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
    return ServerState(model_params=dict(aggr_state.params), round=inter_state.round + 1)
""".trimIndent()

  private val minimalPyproject = """
[project]
name = "sandbox-test-plan"
version = "1.0.0"
requires-python = ">=3.10"
dependencies = ["ifed-sdk==3.0.0", "torch==2.11.0"]
""".trimIndent()

  private fun createMinimalPtPlan(planDir: Path): Path {
    val planPath = planDir.resolve("plan.pt")
    ZipOutputStream(Files.newOutputStream(planPath)).use { zos ->
      zos.putNextEntry(ZipEntry("server.py"))
      zos.write(minimalServerPy.toByteArray())
      zos.closeEntry()
      zos.putNextEntry(ZipEntry("pyproject.toml"))
      zos.write(minimalPyproject.toByteArray())
      zos.closeEntry()
    }
    return planPath
  }

  // Agent-plan zip with a real scripted model.pt; PytorchServerEngine.init
  // uses it as the round-1 weight source.
  private fun createMinimalAgentPlan(planDir: Path): Path {
    val venvDir = Path.of(System.getProperty("pytorch.test.venv"))
    val modelPt = planDir.resolve("model.pt")
    val makeScript = planDir.resolve("_make_model.py")
    makeScript.toFile().writeText("""
      import torch
      import torch.nn as nn

      class TinyModel(nn.Module):
          def __init__(self):
              super().__init__()
              self.fc = nn.Linear(2, 1)
          def forward(self, x):
              return self.fc(x)

      torch.jit.save(torch.jit.script(TinyModel()), "${modelPt.toAbsolutePath()}")
    """.trimIndent())
    val python = venvDir.resolve("bin/python").toString()
    val proc = ProcessBuilder(python, makeScript.toString()).redirectErrorStream(true).start()
    val out = proc.inputStream.bufferedReader().readText()
    val exit = proc.waitFor()
    check(exit == 0) { "model.pt creation failed (exit=$exit): $out" }

    val agentPlanPath = planDir.resolve("agent.plan")
    ZipOutputStream(Files.newOutputStream(agentPlanPath)).use { zos ->
      zos.putNextEntry(ZipEntry("model.pt"))
      Files.newInputStream(modelPt).use { it.copyTo(zos) }
      zos.closeEntry()
    }
    return agentPlanPath
  }

  // ---------------------------------------------------------------------------
  // Test 1 (core regression guard): sandbox worker with IFED_LIBPYTHON_PATH
  //         wired via extraEnv must complete a PyTorch Init phase.
  //
  // This is the exact wiring path exercised by Simulator.serverSandboxSetup()
  // and executor/server Main.kt. Failure here == regression in the portable
  // libpython change.
  // ---------------------------------------------------------------------------

  @Test
  fun `sandbox worker with IFED_LIBPYTHON_PATH in extraEnv successfully runs pytorch init`(
    @TempDir tempDir: Path,
  ) = runTest(timeout = 120.seconds) {
    val venvDir = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))

    // Step 1: probe the venv — mirrors production call in Simulator.serverSandboxSetup()
    val runtime = PytorchServerRuntimeProbe.probe(venvDir)

    // Step 2: build readable paths — venv + basePrefix + framework/lib dir(s).
    val readablePaths = mutableListOf<Path>(venvDir, runtime.basePrefix)
    readablePaths.addAll(runtime.extraReadablePaths)
    // test venv installs the SDK editable; the sandbox must read the project source it points at
    readablePaths.add(Path.of(requireNotNull(System.getProperty("projectDir")), "engine/pytorch/python"))

    // Step 3: construct SandboxServerEngineConfig with extraEnv containing IFED_LIBPYTHON_PATH
    //         This mirrors the exact pattern in Simulator.serverSandboxSetup() and Main.kt.
    val config = SandboxServerEngineConfig(
      venvDir = venvDir.toString(),
      pool = WorkerPoolConfig(
        workerCount = 1,
        idleTimeout = Duration.ofSeconds(30),
      ),
      isolation = IsolationConfig(
        memoryLimitMb = 1024,
        cpuLimit = 2,
        readablePaths = readablePaths,
      ),
      extraEnv = mapOf(
        "IFED_LIBPYTHON_PATH" to runtime.libpython.toAbsolutePath().toString(),
        "PYTHONHOME" to runtime.basePrefix.toAbsolutePath().toString(),
      ),
      envFactory = NoopTaskEnvironmentFactory,
    )

    // Step 4: start the factory and obtain a PYTORCH engine
    factory = SandboxServerEngineFactory(config)
    factory.start()
    val engine = factory.create(ExecutionEngineType.PYTORCH)

    // Step 5: run Init — the worker process will call PytorchServerBridge.setup() which
    //         reads IFED_LIBPYTHON_PATH, calls nativePreloadLibpython, then Py_Initialize,
    //         then evaluates server.py::init(). Any libpython resolution failure surfaces
    //         here as a RuntimeException or process crash.
    val planPath = createMinimalPtPlan(tempDir)
    val agentPlanPath = createMinimalAgentPlan(tempDir)
    val serverStatePath = tempDir.resolve("server.state")

    engine.init(
      InitEngineContext(
        planPath = planPath.toString(),
        serverStatePath = serverStatePath.toString(),
        agentPlanPath = agentPlanPath.toString(),
        taskId = "test-task",
      )
    )

    assertTrue(
      Files.isRegularFile(serverStatePath),
      "server state file must exist after a successful Init; expected at $serverStatePath"
    )
    assertTrue(
      Files.size(serverStatePath) > 0L,
      "server state file must be non-empty; got ${Files.size(serverStatePath)} bytes"
    )
  }

  // ---------------------------------------------------------------------------
  // Test 2: Wiring contract — the value placed in extraEnv under IFED_LIBPYTHON_PATH
  //         must be an absolute path to an existing file.
  //
  // This test exercises the probe-to-extraEnv wiring contract independently of
  // a sandbox spawn, making it fast and runnable without a full stack.
  // ---------------------------------------------------------------------------

  @Test
  fun `probe-derived IFED_LIBPYTHON_PATH is an absolute path to an existing libpython`() {
    val venvDir = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))
    val runtime = PytorchServerRuntimeProbe.probe(venvDir)

    val libpythonPath = runtime.libpython.toAbsolutePath().toString()

    assertTrue(
      libpythonPath.isNotEmpty(),
      "IFED_LIBPYTHON_PATH value must be non-empty"
    )
    assertTrue(
      Path.of(libpythonPath).isAbsolute,
      "IFED_LIBPYTHON_PATH must be an absolute path (sandbox workers run with cleared env; " +
        "relative paths would resolve incorrectly). Got: $libpythonPath"
    )
    assertTrue(
      Files.exists(Path.of(libpythonPath)),
      "IFED_LIBPYTHON_PATH must point to an existing file. Got: $libpythonPath"
    )
    assertTrue(
      !Files.isDirectory(Path.of(libpythonPath)),
      "IFED_LIBPYTHON_PATH must be a file, not a directory. Got: $libpythonPath"
    )
  }

  // ---------------------------------------------------------------------------
  // Test 3: Sandbox readable paths — the paths derived from the probe include
  //         the libpython parent directory (or an ancestor) so that the OS-level
  //         sandbox profile permits dlopen to follow the library path.
  // ---------------------------------------------------------------------------

  @Test
  fun `readable paths from probe include an ancestor of the libpython file`() {
    val venvDir = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))
    val runtime = PytorchServerRuntimeProbe.probe(venvDir)

    val readablePaths: List<Path> = buildList {
      add(venvDir)
      add(runtime.basePrefix)
      addAll(runtime.extraReadablePaths)
    }

    val libpython = runtime.libpython.toAbsolutePath()
    val covered = readablePaths.any { rp ->
      val absRp = rp.toAbsolutePath()
      libpython.startsWith(absRp)
    }

    assertTrue(
      covered,
      "Readable paths must include the libpython file ($libpython) or one of its ancestor " +
        "directories so the sandbox profile allows dlopen to open it. " +
        "Got readable paths: $readablePaths"
    )
  }
}
