package org.jetbrains.ifed.engine.api.server

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import java.nio.file.Path

data class LaunchConfig(
  val extraArgs: List<String> = emptyList(),
  val extraEnv: Map<String, String> = emptyMap(),
)

interface TaskEnvironment : AutoCloseable {
  val descriptor: String
  fun install(targetDir: Path): LaunchConfig
  override fun close()
}

interface TaskEnvironmentFactory {
  fun create(engineType: ExecutionEngineType, envDir: Path): TaskEnvironment
  fun dependencies(engineType: ExecutionEngineType): Map<String, String>
}

object NoopTaskEnvironment : TaskEnvironment {
  override val descriptor: String = ""
  override fun install(targetDir: Path) = LaunchConfig()
  override fun close() {}
}

object NoopTaskEnvironmentFactory : TaskEnvironmentFactory {
  override fun create(engineType: ExecutionEngineType, envDir: Path) = NoopTaskEnvironment
  override fun dependencies(engineType: ExecutionEngineType) = emptyMap<String, String>()
}
