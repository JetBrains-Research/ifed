import io.grpc.netty.NettyServerBuilder
import io.netty.channel.unix.DomainSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.engine.sandbox.transport.WorkerTransport
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class TestExecuteService : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
  override suspend fun execute(request: ExecuteRequest): ExecuteResponse = ExecuteResponse.getDefaultInstance()
}

class ThrowingExecuteService : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
  override suspend fun execute(request: ExecuteRequest): ExecuteResponse = throw RuntimeException("execute failed")
}

class DelayedThrowingExecuteService : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
  override suspend fun execute(request: ExecuteRequest): ExecuteResponse {
    delay(50)
    throw RuntimeException("execute failed")
  }
}

class TestInProcessWorkerRuntime(
  private val workDir: Path,
  private val socketPath: Path,
  override val workerId: String,
  private val service: SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase = TestExecuteService()
) : WorkerRuntime {

  init {
    require(Files.isDirectory(workDir)) { "Work directory '$workDir' does not exist or is not a directory" }
  }

  @Volatile
  private var transport = WorkerTransport()
  @Volatile
  private var server = buildServer(transport)

  private fun buildServer(t: WorkerTransport) = NettyServerBuilder.forAddress(DomainSocketAddress(socketPath.toFile()))
    .channelType(t.channelType)
    .bossEventLoopGroup(t.eventLoopGroup)
    .workerEventLoopGroup(t.eventLoopGroup)
    .addService(service)
    .build()

  override suspend fun start(): Path = withContext(Dispatchers.IO) {
    try {
      Files.deleteIfExists(socketPath)
      if (server.isShutdown) {
        transport = WorkerTransport()
        server = buildServer(transport)
      }
      server.start()
      socketPath
    } catch (e: Exception) {
      Files.deleteIfExists(socketPath)
      throw e
    }
  }

  override suspend fun stop(): Unit = withContext(Dispatchers.IO) {
    try {
      server.shutdown()
      if (!server.awaitTermination(5, TimeUnit.SECONDS)) {
        server.shutdownNow()
      }
    } catch (e: Exception) {
      server.shutdownNow()
    }
    transport.close()
    try {
      Files.deleteIfExists(socketPath)
    } catch (e: Exception) {
    }
  }

  override suspend fun wait() = withContext(Dispatchers.IO) {
    server.awaitTermination()
  }

  override fun alive() = !server.isShutdown
}

class TestInProcessWorkerRuntimeFactory(
  private val baseDir: Path
) : WorkerRuntimeFactory {

  val runtimes = mutableListOf<TestInProcessWorkerRuntime>()
  private var counter = 0

  override fun create(): WorkerRuntime {
    counter++
    val id = counter
    val workDir = baseDir.resolve("worker-$id").also { Files.createDirectories(it) }
    val socketPath = baseDir.resolve("worker-$id.sock")
    val runtime = TestInProcessWorkerRuntime(workDir, socketPath, "worker-$id")
    runtimes.add(runtime)
    return runtime
  }
}

class ThrowingExecuteWorkerRuntimeFactory(private val baseDir: Path) : WorkerRuntimeFactory {

  override fun create(): WorkerRuntime {
    val id = System.currentTimeMillis()
    val workDir = baseDir.resolve("worker-$id").also { Files.createDirectories(it) }
    val socketPath = baseDir.resolve("worker-throw-$id.sock")
    return TestInProcessWorkerRuntime(workDir, socketPath, "worker-$id", ThrowingExecuteService())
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

class MixedWorkerRuntimeFactory(private val baseDir: Path) : WorkerRuntimeFactory {
  private var count = 0

  override fun create(): WorkerRuntime {
    count++
    val id = count
    val workDir = baseDir.resolve("worker-$id").also { Files.createDirectories(it) }
    val socketPath = baseDir.resolve("worker-mixed-$id.sock")
    val service = if (id == 1) DelayedThrowingExecuteService() else TestExecuteService()
    return TestInProcessWorkerRuntime(workDir, socketPath, "worker-$id", service)
  }
}
