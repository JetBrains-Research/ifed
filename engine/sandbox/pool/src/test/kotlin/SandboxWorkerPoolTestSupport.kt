package org.jetbrains.ifed.engine.sandbox.pool

import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntime
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.worker.CoreWorkerRuntime
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt
import java.nio.file.Files
import java.nio.file.Path

class TestExecuteService : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
  override suspend fun execute(request: ExecuteRequest): ExecuteResponse = ExecuteResponse.getDefaultInstance()
}

class ThrowingExecuteService : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
  override suspend fun execute(request: ExecuteRequest): ExecuteResponse = throw RuntimeException("execute failed")
}

class ErrorResponseService : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
  override suspend fun execute(request: ExecuteRequest): ExecuteResponse =
    ExecuteResponse.newBuilder().setError("execution error").build()
}

class TestCoreWorkerRuntimeFactory(
  private val baseDir: Path
) : WorkerRuntimeFactory {

  val runtimes = mutableListOf<CoreWorkerRuntime>()
  private var counter = 0

  override fun create(): WorkerRuntime {
    counter++
    val id = counter
    Files.createDirectories(baseDir.resolve("worker-$id"))
    val socketPath = baseDir.resolve("worker-$id.sock")
    val runtime = CoreWorkerRuntime(socketPath, "worker-$id", TestExecuteService())
    runtimes.add(runtime)
    return runtime
  }
}

class ThrowingExecuteWorkerRuntimeFactory(private val baseDir: Path) : WorkerRuntimeFactory {
  private var counter = 0

  override fun create(): WorkerRuntime {
    counter++
    val id = counter
    Files.createDirectories(baseDir.resolve("worker-throw-$id"))
    val socketPath = baseDir.resolve("worker-throw-$id.sock")
    return CoreWorkerRuntime(socketPath, "worker-throw-$id", ThrowingExecuteService())
  }
}

class ErrorResponseWorkerRuntimeFactory(private val baseDir: Path) : WorkerRuntimeFactory {
  private var counter = 0

  override fun create(): WorkerRuntime {
    counter++
    val id = counter
    Files.createDirectories(baseDir.resolve("worker-error-$id"))
    val socketPath = baseDir.resolve("worker-error-$id.sock")
    return CoreWorkerRuntime(socketPath, "worker-error-$id", ErrorResponseService())
  }
}

class FailingStartRuntime(override val workerId: String = "failing") : WorkerRuntime {
  override suspend fun start(launch: LaunchConfig?): Path = throw RuntimeException("start failed")
  override suspend fun stop() {}
  override suspend fun wait() {}
  override fun alive() = false
}

class FailingStartRuntimeFactory : WorkerRuntimeFactory {
  override fun create(): WorkerRuntime = FailingStartRuntime()
}

class AlwaysDeadRuntime(override val workerId: String = "dead") : WorkerRuntime {
  override suspend fun start(launch: LaunchConfig?): Path = Path.of("/tmp/dead.sock")
  override suspend fun stop() {}
  override suspend fun wait() {}
  override fun alive() = false
}

class AlwaysDeadRuntimeFactory : WorkerRuntimeFactory {
  override fun create(): WorkerRuntime = AlwaysDeadRuntime()
}

