package org.jetbrains.ifed.engine.sandbox.pool

import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.api.server.TaskEnvironment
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

/** Counts start/stop calls on the delegate; the pool reuses the same runtime object across a recycle. */
class CountingWorkerRuntime(private val delegate: CoreWorkerRuntime) : WorkerRuntime {
  var startCount = 0
    private set
  var stopCount = 0
    private set

  override val workerId: String get() = delegate.workerId
  override suspend fun start(launch: LaunchConfig): Path {
    startCount++
    return delegate.start(launch)
  }
  override suspend fun stop() {
    stopCount++
    delegate.stop()
  }
  override suspend fun wait() = delegate.wait()
  override fun alive() = delegate.alive()
}

class CountingWorkerRuntimeFactory(private val baseDir: Path) : WorkerRuntimeFactory {
  val runtimes = mutableListOf<CountingWorkerRuntime>()
  private var counter = 0

  override fun create(): WorkerRuntime {
    counter++
    val id = counter
    Files.createDirectories(baseDir.resolve("worker-count-$id"))
    val socketPath = baseDir.resolve("worker-count-$id.sock")
    val runtime = CountingWorkerRuntime(CoreWorkerRuntime(socketPath, "worker-count-$id", TestExecuteService()))
    runtimes.add(runtime)
    return runtime
  }
}

/** Fixed-descriptor environment for exercising descriptor + affinity routing. */
class FakeTaskEnvironment(override val descriptor: String) : TaskEnvironment {
  override fun install(targetDir: Path) = LaunchConfig()
  override fun close() {}
}

class FailingStartRuntime(override val workerId: String = "failing") : WorkerRuntime {
  override suspend fun start(launch: LaunchConfig): Path = throw RuntimeException("start failed")
  override suspend fun stop() {}
  override suspend fun wait() {}
  override fun alive() = false
}

class FailingStartRuntimeFactory : WorkerRuntimeFactory {
  override fun create(): WorkerRuntime = FailingStartRuntime()
}

class AlwaysDeadRuntime(override val workerId: String = "dead") : WorkerRuntime {
  override suspend fun start(launch: LaunchConfig): Path = Path.of("/tmp/dead.sock")
  override suspend fun stop() {}
  override suspend fun wait() {}
  override fun alive() = false
}

class AlwaysDeadRuntimeFactory : WorkerRuntimeFactory {
  override fun create(): WorkerRuntime = AlwaysDeadRuntime()
}

