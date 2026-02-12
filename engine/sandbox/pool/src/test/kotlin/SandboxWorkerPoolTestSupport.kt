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

  override fun create(): WorkerRuntime {
    val id = System.currentTimeMillis()
    Files.createDirectories(baseDir.resolve("worker-$id"))
    val socketPath = baseDir.resolve("worker-throw-$id.sock")
    return CoreWorkerRuntime(socketPath, "worker-$id", ThrowingExecuteService())
  }
}

class FailingStartRuntime(override val workerId: String = "failing") : WorkerRuntime {
  override suspend fun start(): Path = throw RuntimeException("start failed")
  override suspend fun stop() {}
  override suspend fun wait() {}
  override fun alive() = false
}

class FailingStartRuntimeFactory : WorkerRuntimeFactory {
  override fun create(): WorkerRuntime = FailingStartRuntime()
}

