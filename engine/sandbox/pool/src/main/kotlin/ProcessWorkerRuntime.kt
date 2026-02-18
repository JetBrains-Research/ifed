package org.jetbrains.ifed.engine.sandbox.pool

import kotlinx.coroutines.*
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntime
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.util.*
import java.util.concurrent.TimeUnit

data class SubProcessWorkerRuntimeConfig(
  val tffBatchSize: Int = 1,
)

class SubProcessWorkerRuntimeFactory(
  private val config: SubProcessWorkerRuntimeConfig,
  private val isolationFactory: ProcessIsolationFactory,
) : WorkerRuntimeFactory {
  private val jarPath: Path by lazy {
    val tempFile = Files.createTempFile(Path.of("/tmp"), "ifed-worker-", ".jar").also { it.toFile().deleteOnExit() }
    SubProcessWorkerRuntimeFactory::class.java.getResourceAsStream("/embedded/worker.jar")
      ?.use { Files.copy(it, tempFile, StandardCopyOption.REPLACE_EXISTING) }
      ?: error("Embedded worker JAR not found on classpath")
    Files.setPosixFilePermissions(tempFile, PosixFilePermissions.fromString("rw-r--r--"))
    tempFile
  }

  override fun create() = ProcessWorkerRuntime(config, jarPath, isolationFactory)
}

class ProcessWorkerRuntime(
  private val config: SubProcessWorkerRuntimeConfig,
  private val jarPath: Path,
  isolationFactory: ProcessIsolationFactory,
) : WorkerRuntime {
  companion object {
    private val log = LoggerFactory.getLogger(ProcessWorkerRuntime::class.java)
  }

  override val workerId: String = UUID.randomUUID().toString()
  private val paths = WorkerPaths(workerId)
  private val isolation = isolationFactory.create(workerId)
  private var process: Process? = null
  private var logJob: Job? = null
  private val simulationMode = System.getProperty("SIMULATION_MODE")?.toBoolean() ?: false

  override suspend fun start(): Path = withContext(Dispatchers.IO) {
    if (process != null) return@withContext paths.socketPath
    paths.create()
    isolation.setup()
    val args = listOf(
      "-jar", jarPath.toString(),
      "--socket", paths.socketPath.toString(),
      "--id", workerId,
      "--tff-batch-size", config.tffBatchSize.toString()
    )

    /*val args = buildList {
      add(javaHome.resolve("bin/java"))
      if (simulationMode) add("-DSIMULATION_MODE=true")
      addAll(
        listOf(
          "-jar", jarPath.toString(),
          "--socket", paths.socketPath.toString(),
          "--id", workerId,
          "--tff-batch-size", config.tffBatchSize.toString()
        )
      )
    }*/

    val command = isolation.javaCommand(args)
    log.debug("Starting worker process: ${command.joinToString(" ")}")
    val running = ProcessBuilder(command)
      .directory(paths.tmpDir.toFile())
      .redirectErrorStream(true)
      .start()

    logJob = CoroutineScope(Dispatchers.IO).launch {
      running.inputStream.bufferedReader().useLines { lines ->
        lines.forEach { line ->
          if (simulationMode && line.startsWith("#")) {
            println(line)
          }
          log.debug("[worker-$workerId] $line")
        }
      }
    }

    log.info("Started worker process $workerId (PID: ${running.pid()}, workDir: ${paths.workDir})")
    val maxWaitTime = Duration.ofSeconds(10)
    val startTime = Instant.now()
    while (!Files.exists(paths.socketPath)) {
      if (Instant.now().minus(maxWaitTime) > startTime) {
        running.destroyForcibly()
        throw RuntimeException("Worker $workerId failed to create socket file ${paths.socketPath}.")
      }
      delay(100)
    }

    process = running
    log.info("Worker $workerId is ready")
    return@withContext paths.socketPath
  }

  override suspend fun stop() = withContext(Dispatchers.IO) {
    val running = process
    process = null
    if (running == null) return@withContext

    log.info("Stopping worker $workerId")
    try {
      running.destroy()
      val waitResult = running.waitFor(5, TimeUnit.SECONDS)
      if (!waitResult) {
        running.destroyForcibly()
      }
    } catch (e: Exception) {
      log.warn("Error stopping process for worker $workerId: ${e.message}")
    }

    logJob?.cancelAndJoin()
    logJob = null
    isolation.close()
    paths.delete()
    try {
      Files.deleteIfExists(paths.socketPath)
    } catch (e: Exception) {
      log.warn("Error deleting socket file for worker $workerId: ${e.message}")
    }

    log.info("Worker $workerId stopped")
  }

  override suspend fun wait(): Unit = withContext(Dispatchers.IO) {
    process?.waitFor() ?: throw IllegalStateException("Worker $workerId not started")
  }

  override fun alive() = process?.isAlive == true
}
