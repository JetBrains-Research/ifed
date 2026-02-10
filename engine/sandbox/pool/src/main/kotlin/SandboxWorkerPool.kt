import io.grpc.ManagedChannel
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.ifed.engine.server.sandbox.factory.createUnixDomainSocketChannel
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpc
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

data class ColdWorker(val id: Int)

data class HotWorker(
  val id: Int,
  val channel: ManagedChannel,
  val stub: SandboxEngineGrpc.SandboxEngineBlockingStub,
  val socketPath: Path,
  val process: Process,
  var lastAccessTime: Long = System.currentTimeMillis()
)

data class SandboxWorkerPoolConfig(
  val poolSize: Int = 4,
  val workerJarPath: Path,
  val workDir: Path,
  val socketDir: Path = Paths.get(System.getProperty("java.io.tmpdir"), "ifed-sandbox"),
  val workerIdleTimeout: Duration = 5.minutes,
  val cooldownCheckInterval: Duration = 30.seconds
)

class SandboxWorkerPool(
  private val config: SandboxWorkerPoolConfig,
  private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
) : Closeable {

  private val log = LoggerFactory.getLogger(SandboxWorkerPool::class.java)

  private val coldWorkers = Channel<ColdWorker>(config.poolSize)

  private val hotWorkers = Channel<HotWorker>(config.poolSize)

  private val hotWorkersMutex = Mutex()

  private val hotWorkersById = mutableMapOf<Int, HotWorker>()

  private var cooldownJob: Job? = null
  private var isRunning = true

  init {
    Files.createDirectories(config.socketDir)

    scope.launch {
      repeat(config.poolSize) { id ->
        coldWorkers.send(ColdWorker(id))
      }
      log.info("Initialized worker pool with ${config.poolSize} cold workers")
    }

    startCooldownProcess()
  }

  suspend fun post(request: ExecuteRequest): ExecuteResponse {
    val hotWorker = hotWorkers.tryReceive().getOrNull()

    return if (hotWorker != null) {
      try {
        log.debug("Using hot worker ${hotWorker.id}")
        executeOnHotWorker(hotWorker, request)
      } finally {
        hotWorker.lastAccessTime = System.currentTimeMillis()
        hotWorkers.send(hotWorker)
      }
    } else {
      val coldWorker = coldWorkers.receive()
      log.debug("Starting cold worker ${coldWorker.id}")
      val newHotWorker = startWorker(coldWorker)

      try {
        executeOnHotWorker(newHotWorker, request)
      } finally {
        hotWorkersMutex.withLock {
          hotWorkersById[newHotWorker.id] = newHotWorker
        }
        hotWorkers.send(newHotWorker)
      }
    }
  }

  private suspend fun executeOnHotWorker(worker: HotWorker, request: ExecuteRequest): ExecuteResponse =
    withContext(Dispatchers.IO) {
      worker.stub.execute(request)
    }

  private suspend fun startWorker(coldWorker: ColdWorker): HotWorker = withContext(Dispatchers.IO) {
    val workerId = coldWorker.id
    val socketPath = config.socketDir.resolve("worker-$workerId.sock")

    Files.deleteIfExists(socketPath)

    val processBuilder = ProcessBuilder(
      "java",
      "-jar",
      config.workerJarPath.toString(),
      "--work-dir", config.workDir.toString(),
      "--socket", socketPath.toString()
    )

    val process = processBuilder.start()
    log.info("Started worker process $workerId (PID: ${process.pid()})")

    val maxWaitTime = 10.seconds
    val startTime = System.currentTimeMillis()
    while (!Files.exists(socketPath)) {
      if (System.currentTimeMillis() - startTime > maxWaitTime.inWholeMilliseconds) {
        process.destroyForcibly()
        throw RuntimeException("Worker $workerId failed to create socket file within timeout")
      }
      delay(100)
    }

    val channel = createUnixDomainSocketChannel(socketPath)
    val stub = SandboxEngineGrpc.newBlockingStub(channel)

    log.info("Worker $workerId is ready")

    HotWorker(
      id = workerId,
      channel = channel,
      stub = stub,
      socketPath = socketPath,
      process = process
    )
  }

  private suspend fun stopWorker(worker: HotWorker) {
    log.info("Stopping worker ${worker.id}")

    try {
      worker.channel.shutdown()
      worker.channel.awaitTermination(5, TimeUnit.SECONDS)
    } catch (e: Exception) {
      log.warn("Error shutting down channel for worker ${worker.id}: ${e.message}")
    }

    try {
      worker.process.destroy()
      if (!worker.process.waitFor(5, TimeUnit.SECONDS)) {
        worker.process.destroyForcibly()
      }
    } catch (e: Exception) {
      log.warn("Error stopping process for worker ${worker.id}: ${e.message}")
    }

    try {
      Files.deleteIfExists(worker.socketPath)
    } catch (e: Exception) {
      log.warn("Error deleting socket file for worker ${worker.id}: ${e.message}")
    }

    coldWorkers.send(ColdWorker(worker.id))
    log.info("Worker ${worker.id} stopped and returned to cold pool")
  }

  private fun startCooldownProcess() {
    cooldownJob = scope.launch {
      while (isRunning) {
        delay(config.cooldownCheckInterval)

        try {
          cooldownIdleWorkers()
        } catch (e: Exception) {
          log.error("Error in cooldown process", e)
        }
      }
    }
  }

  private suspend fun cooldownIdleWorkers() {
    val now = System.currentTimeMillis()
    val idleTimeoutMs = config.workerIdleTimeout.inWholeMilliseconds
    val workersToStop = mutableListOf<HotWorker>()

    hotWorkersMutex.withLock {
      hotWorkersById.values.forEach { worker ->
        if (now - worker.lastAccessTime > idleTimeoutMs) {
          workersToStop.add(worker)
        }
      }

      workersToStop.forEach { worker ->
        hotWorkersById.remove(worker.id)
      }
    }

    if (workersToStop.isNotEmpty()) {
      log.info("Cooling down ${workersToStop.size} idle workers")
      workersToStop.forEach { worker ->
        hotWorkers.tryReceive().getOrNull()?.let { receivedWorker ->
          if (receivedWorker.id != worker.id) {
            hotWorkers.send(receivedWorker)
          }
        }

        stopWorker(worker)
      }
    }
  }

  override fun close() {
    log.info("Shutting down worker pool")
    isRunning = false
    cooldownJob?.cancel()

    runBlocking {
      hotWorkersMutex.withLock {
        hotWorkersById.values.toList().forEach { worker ->
          stopWorker(worker)
        }
        hotWorkersById.clear()
      }

      coldWorkers.close()
      hotWorkers.close()
    }

    scope.cancel()
    log.info("Worker pool shut down")
  }
}
