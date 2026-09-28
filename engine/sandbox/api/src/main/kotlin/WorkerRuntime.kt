package org.jetbrains.ifed.engine.sandbox.api

import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.engine.api.common.*
import org.jetbrains.ifed.engine.api.server.LaunchConfig
import java.nio.file.Path

/// @warning this API is not thread-safe and not assume concurrent access
interface WorkerRuntime : AutoCloseable {
  val workerId: String

  /// @return path to a socket file
  suspend fun start(launch: LaunchConfig = LaunchConfig()): Path
  suspend fun stop()
  suspend fun wait()
  fun alive(): Boolean
  fun memoryFailure(): WorkerMemoryLimitException? = null

  override fun close() = runBlocking { stop() }
}

interface WorkerRuntimeFactory {
  fun create(): WorkerRuntime
}

class WorkerMemoryLimitException : RuntimeException("WORKER_MEMORY_LIMIT: The worker cgroup recorded an OOM kill."), DiagnosedFailure {
  override val reason = FailureReason.WORKER_OOM_KILLED
  override val stage = ExecutionStage.UNKNOWN
}
