import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironmentFactory
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineConfig
import org.jetbrains.ifed.engine.pytorch.server.PytorchServerRuntimeProbe
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import java.nio.file.Path
import java.time.Duration

/**
 * Centralised helper that builds a [SandboxServerEngineConfig] for PyTorch integration tests.
 *
 * The bridge dylib is no longer linked against libpython at build time; it resolves libpython
 * at runtime via [IFED_LIBPYTHON_PATH][org.jetbrains.ifed.engine.pytorch.server.PytorchServerBridge].
 * This helper calls [PytorchServerRuntimeProbe.probe] once per test setup and threads the
 * resulting [IFED_LIBPYTHON_PATH] into [SandboxServerEngineConfig.extraEnv], mirroring the
 * production wiring in [org.jetbrains.ifed.tool.Simulator.serverSandboxSetup] and
 * [org.jetbrains.ifed.executor.service.main].
 *
 * Decision rationale (option (a) from the integration-tester plan): wiring is kept in test
 * code rather than in Gradle `tasks.test { environment(...) }` blocks, so it works identically
 * regardless of how the tests are invoked and does not require Gradle config-time probing.
 */
object TestPytorchSandboxConfig {

  /**
   * Creates a [SandboxServerEngineConfig] suitable for PyTorch integration tests.
   *
   * @param venvDir Path to the Python virtual environment used for the test.
   * @param workerCount Number of sandbox workers. Defaults to 1 for isolation between tests.
   * @param memoryLimitMb Sandbox memory ceiling in MiB.
   * @param cpuLimit Number of logical CPUs the sandbox may use.
   * @param tffBatchSize TFF batch size passed to the worker. Defaults to 1 for predictability.
   */
  fun create(
    venvDir: Path,
    workerCount: Int = 1,
    memoryLimitMb: Int = 1024,
    cpuLimit: Int = 2,
    tffBatchSize: Int = 1,
  ): SandboxServerEngineConfig {
    val baseReadablePaths = mutableListOf<Path>(venvDir)
    val extraEnv = mutableMapOf<String, String>()

    try {
      val runtime = PytorchServerRuntimeProbe.probe(venvDir)
      baseReadablePaths.add(runtime.basePrefix)
      baseReadablePaths.addAll(runtime.extraReadablePaths)
      extraEnv["IFED_LIBPYTHON_PATH"] = runtime.libpython.toAbsolutePath().toString()
    } catch (e: Exception) {
      // On Linux the auto-glob fallback in python_embed.cpp still kicks in; log and continue.
      System.err.println(
        "[TestPytorchSandboxConfig] WARNING: Failed to probe venv Python runtime at $venvDir; " +
          "IFED_LIBPYTHON_PATH will not be set. Linux glob fallback may still succeed. " +
          "Cause: ${e.message}"
      )
    }

    return SandboxServerEngineConfig(
      tffBatchSize = tffBatchSize,
      venvDir = venvDir.toString(),
      pool = WorkerPoolConfig(
        workerCount = workerCount,
        idleTimeout = Duration.ofMinutes(10),
      ),
      isolation = IsolationConfig(
        memoryLimitMb = memoryLimitMb,
        cpuLimit = cpuLimit,
        readablePaths = baseReadablePaths,
      ),
      extraEnv = extraEnv,
      envFactory = NoopTaskEnvironmentFactory,
    )
  }
}
