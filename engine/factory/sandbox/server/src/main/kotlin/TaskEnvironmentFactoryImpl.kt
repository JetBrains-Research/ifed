package org.jetbrains.ifed.engine.factory.sandbox.server

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironment
import org.jetbrains.ifed.engine.api.server.TaskEnvironment
import org.jetbrains.ifed.engine.api.server.TaskEnvironmentFactory
import org.jetbrains.ifed.engine.pytorch.common.PytorchRuntime
import org.jetbrains.ifed.engine.pytorch.server.PytorchTaskEnvironment
import java.nio.file.Path

class TaskEnvironmentFactoryImpl(
  private val baseVenvDir: Path,
) : TaskEnvironmentFactory {

  override fun create(engineType: ExecutionEngineType): TaskEnvironment = when (engineType) {
    ExecutionEngineType.PYTORCH -> PytorchTaskEnvironment(baseVenvDir)
    else -> NoopTaskEnvironment
  }

  // Probed, not declared: a plan is checked against the runtime that will load it, and every
  // fact is version-locked — cloudpickled bytecode to the interpreter minor, TorchScript to
  // the torch minor, the bundle envelope to the ABI major. Each costs a subprocess, so
  // resolve once.
  private val pytorch: Map<String, String> by lazy {
    mapOf(
      PytorchRuntime.PYTHON to PytorchTaskEnvironment.pythonVersion(baseVenvDir),
      PytorchRuntime.TORCH to PytorchRuntime.torchVersion(baseVenvDir),
      PytorchRuntime.ABI to PytorchRuntime.abiVersion(baseVenvDir),
    )
  }

  override fun dependencies(): Map<String, Map<String, String>> = mapOf("pytorch" to pytorch)
}
