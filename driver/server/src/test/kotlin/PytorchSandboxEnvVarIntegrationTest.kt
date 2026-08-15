import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.PrepareEngineContext
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironmentFactory
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineConfig
import org.jetbrains.ifed.common.pyruntime.PythonRuntimeProbe
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineFactory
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
 *   1. [PythonRuntimeProbe.probe] shells out to the venv's python3 interpreter and
 *      returns [org.jetbrains.ifed.common.pyruntime.PythonRuntime].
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

  // A real plan, compiled by the real compiler: the sandbox loads a cloudpickled
  // callbacks bundle, so a hand-written server.py would never be read.
  private val minimalPlanPy = """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params

class Xs(Dataset):
    x = Float()
    y = Float()

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]

class AggrState(NamedTuple):
    params: Dict[str, torch.Tensor]

class ServerState(NamedTuple):
    model_params: Optional[Dict[str, torch.Tensor]]
    round: int

class InterState(NamedTuple):
    round: int

class TinyModel(FederatedModel):
    def __init__(self):
        super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1)), batch_size=2)
        self.fc = nn.Linear(1, 1)
    def source(self, data: Xs) -> Dict[str, torch.Tensor]:
        return data.tensors()
    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return self.fc(data["x"].unsqueeze(1)).squeeze(-1)
    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return torch.nn.functional.mse_loss(output, data["y"])
    def load(self, state: AgentState) -> None:
        load_params(state.params)
    def dump(self) -> AgentState:
        return AgentState(params=dump_params())

def init(dir) -> ServerState:
    return ServerState(model_params=dict(TinyModel().state_dict()), round=0)

def prepare(server_state: ServerState):
    return AgentState(params=server_state.model_params), InterState(round=server_state.round)

def aggregate(agent_states: list[AgentState]) -> AggrState:
    return AggrState(
        params={k: torch.stack([s.params[k] for s in agent_states]).mean(0) for k in agent_states[0].params},
    )

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
    return ServerState(model_params=dict(aggr_state.params), round=inter_state.round + 1)
""".trimIndent()

  /** Compiles the plan and returns (server plan zip, the init state a task would submit). */
  private fun compileMinimalPlan(workDir: Path): Pair<Path, Path> {
    val venvDir = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))
    val srcDir = Files.createDirectories(workDir.resolve("plan-src"))
    Files.writeString(srcDir.resolve("plan.py"), minimalPlanPy)
    val buildDir = workDir.resolve("plan-build")
    val process = ProcessBuilder(
      venvDir.resolve("bin/python").toString(), "-m", "ifed.compiler",
      srcDir.toString(), buildDir.toString(),
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    check(process.waitFor() == 0) { "plan compilation failed:\n$output" }

    val planZip = workDir.resolve("plan.pt")
    ZipOutputStream(Files.newOutputStream(planZip)).use { zos ->
      Files.list(buildDir.resolve("server")).use { entries ->
        for (entry in entries) {
          if (!Files.isRegularFile(entry)) continue
          zos.putNextEntry(ZipEntry(entry.fileName.toString()))
          Files.newInputStream(entry).use { it.copyTo(zos) }
          zos.closeEntry()
        }
      }
    }
    return planZip to buildDir.resolve("init_state.pt")
  }


  // ---------------------------------------------------------------------------
  // Test 1 (core regression guard): sandbox worker with IFED_LIBPYTHON_PATH
  //         wired via extraEnv must complete a PyTorch Prepare phase.
  //
  // This is the exact wiring path exercised by Simulator.serverSandboxSetup()
  // and executor/server Main.kt. Failure here == regression in the portable
  // libpython change.
  // ---------------------------------------------------------------------------

  @Test
  fun `sandbox worker with IFED_LIBPYTHON_PATH in extraEnv successfully runs pytorch prepare`(
    @TempDir tempDir: Path,
  ) = runTest(timeout = 120.seconds) {
    val venvDir = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))

    // Step 1: probe the venv — mirrors production call in Simulator.serverSandboxSetup()
    val runtime = PythonRuntimeProbe.probe(venvDir)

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

    // Step 5: run a real phase — the worker calls PytorchServerBridge.setup(), which reads
    //         IFED_LIBPYTHON_PATH, calls nativePreloadLibpython, then Py_Initialize, then
    //         run_phase. Any libpython resolution failure surfaces here as a
    //         RuntimeException or a process crash. (init() is evaluated at compile time
    //         and the server refuses it, so prepare is the phase that exercises this.)
    val (planPath, initState) = compileMinimalPlan(tempDir)
    val serverStatePath = tempDir.resolve("server.state")
    Files.copy(initState, serverStatePath)
    val agentStatePath = tempDir.resolve("agent.state")
    val interStatePath = tempDir.resolve("inter.state")

    engine.prepare(
      PrepareEngineContext(
        planPath = planPath.toString(),
        serverStatePath = serverStatePath.toString(),
        agentStatePath = agentStatePath.toString(),
        interStatePath = interStatePath.toString(),
        taskId = "test-task",
      )
    )

    for (produced in listOf(agentStatePath, interStatePath)) {
      assertTrue(
        Files.isRegularFile(produced) && Files.size(produced) > 0L,
        "phase must have written $produced; got ${if (Files.exists(produced)) Files.size(produced) else -1} bytes",
      )
    }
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
    val runtime = PythonRuntimeProbe.probe(venvDir)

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
    val runtime = PythonRuntimeProbe.probe(venvDir)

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
