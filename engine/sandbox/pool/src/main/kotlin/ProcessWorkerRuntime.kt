package org.jetbrains.ifed.engine.sandbox.pool

import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.logstash.logback.marker.Markers
import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.sandbox.api.WorkerMemoryLimitException
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntime
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import org.slf4j.LoggerFactory
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.util.*
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.TimeUnit

data class ProcessWorkerRuntimeConfig(
  val jvmArgs: List<String> = emptyList(),
  val args: Map<String, String> = emptyMap(),
  val extraEnv: Map<String, String> = emptyMap(),
  // Readiness is progress-based, not a flat deadline: a worker is failed only after it stops
  // making startup progress (no CPU advance and no output) for [readyStallTimeout]. [readyMaxWait]
  // is an absolute backstop against a process that "progresses" forever without becoming ready.
  val readyStallTimeout: Duration = Duration.ofSeconds(30),
  val readyMaxWait: Duration = Duration.ofMinutes(5),
)

/**
 * Tracks whether a starting worker is still making progress so readiness waits on real work, not a
 * flat clock. Progress = the worker's total CPU time advanced (busy cold-starting) or it emitted
 * output since the last poll. Pure and time-injected for testing.
 */
internal class StartupProgressMonitor(
  private val stallTimeout: Duration,
  private val maxWait: Duration,
  startNanos: Long,
) {
  private var lastProgressNanos = startNanos
  private var lastCpuNanos: Long? = null
  private var lastOutputNanos = startNanos

  /** Returns a failure reason if the worker should be given up on, or null to keep waiting. */
  fun poll(nowNanos: Long, elapsed: Duration, cpuNanos: Long?, outputNanos: Long): String? {
    val cpuAdvanced = cpuNanos != null && lastCpuNanos != null && cpuNanos > lastCpuNanos!!
    val emittedOutput = outputNanos > lastOutputNanos
    if (cpuAdvanced || emittedOutput) lastProgressNanos = nowNanos
    if (cpuNanos != null) lastCpuNanos = cpuNanos
    lastOutputNanos = outputNanos

    val stalledFor = Duration.ofNanos(nowNanos - lastProgressNanos)
    if (stalledFor > stallTimeout) return "no startup progress for ${stalledFor.toSeconds()}s"
    if (elapsed > maxWait) return "exceeded absolute cap $maxWait"
    return null
  }
}

interface WorkloadPidObserver {
  suspend fun addPid(pid: Long)
  suspend fun removePid(pid: Long)
}

class ProcessWorkerRuntimeFactory(
  private val config: ProcessWorkerRuntimeConfig,
  private val isolationFactory: ProcessIsolationFactory,
  private val workerJarResourcePath: String,
  private val workloadPidObserver: WorkloadPidObserver? = null,
) : WorkerRuntimeFactory {
  private val jarPath: Path by lazy {
    val tempFile = Files.createTempFile(Path.of("/tmp"), "ifed-worker-", ".jar").also { it.toFile().deleteOnExit() }
    ProcessWorkerRuntimeFactory::class.java.getResourceAsStream(workerJarResourcePath)
      ?.use { Files.copy(it, tempFile, StandardCopyOption.REPLACE_EXISTING) }
      ?: error("Embedded worker JAR not found on classpath at $workerJarResourcePath")
    Files.setPosixFilePermissions(tempFile, PosixFilePermissions.fromString("rw-r--r--"))
    tempFile
  }

  override fun create() = ProcessWorkerRuntime(config, jarPath, isolationFactory, workloadPidObserver)
}

class ProcessWorkerRuntime(
  private val config: ProcessWorkerRuntimeConfig,
  private val jarPath: Path,
  isolationFactory: ProcessIsolationFactory,
  private val workloadPidObserver: WorkloadPidObserver? = null,
) : WorkerRuntime {
  companion object {
    private val log = LoggerFactory.getLogger(ProcessWorkerRuntime::class.java)
    private val json = Json { ignoreUnknownKeys = true }

    private val SKIP_FIELDS = setOf("severity", "message", "timestamp", "@timestamp", "@version", "level_value")
    private val PREFIX_FIELDS = setOf("logger_name", "thread_name")

    // Strip C0 controls (except \t and \n), DEL, and C1 controls. Defends against
    // a plan that prints ANSI/OSC/DCS escape sequences to hijack the user's TTY
    // (cursor moves, scrollback wipe, OSC 52 clipboard writes, fake prompts).
    private val CONTROL_CHARS = Regex("[\u0000-\u0008\u000B-\u001F\u007F-\u009F]")

    private fun stripTerminalControls(line: String): String = line.replace(CONTROL_CHARS, "")

    private fun forwardWorkerLog(workerId: String, line: String) {
      try {
        val obj = json.parseToJsonElement(line).jsonObject
        val severity = obj["severity"]?.jsonPrimitive?.content
        val message = obj["message"]?.jsonPrimitive?.content ?: line
        var marker = Markers.append("worker", workerId)
        for ((key, value) in obj) {
          if (key in SKIP_FIELDS) continue
          val field = if (key in PREFIX_FIELDS) "worker_$key" else key
          marker = marker.and(Markers.append(field, value.jsonPrimitive.content))
        }
        when (severity) {
          "ERROR" -> log.error(marker, message)
          "WARN" -> log.warn(marker, message)
          "INFO" -> log.info(marker, message)
          else -> log.debug(marker, message)
        }
      } catch (_: Exception) {
        log.debug(Markers.append("worker", workerId), line)
      }
    }
  }

  private var scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
  override val workerId: String = UUID.randomUUID().toString()
  private val paths = WorkerPaths(workerId)
  private val isolation = isolationFactory.create(workerId)

  @Volatile
  private var process: Process? = null

  @Volatile
  private var pid: Long? = null
  private var needsCleanup = false
  private var isolationStarted = false
  private var initialOomKills: Long? = null
  private var memoryFailure: WorkerMemoryLimitException? = null

  // Heartbeat for progress-based readiness: bumped whenever the worker emits any output.
  @Volatile
  private var lastWorkerOutputNanos = System.nanoTime()
  private val simulationMode = System.getProperty("SIMULATION_MODE")?.toBoolean() ?: false

  // Worker output tail, surfaced in the failure message when a worker exits before ready.
  private val recentOutput = ConcurrentLinkedDeque<String>()

  override suspend fun start(launch: LaunchConfig): Path {
    if (process != null) return paths.socketPath
    if (needsCleanup) stop()
    needsCleanup = true
    scope.cancel()
    scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    lastWorkerOutputNanos = System.nanoTime()
    recentOutput.clear()
    initialOomKills = null
    memoryFailure = null
    try {
      paths.create()
      val workerJarPath = linkJar()
      isolationStarted = true
      isolation.setup()
      initialOomKills = isolation.oomKillCount()
      val mergedArgs = config.args + launch.args
      val args = config.jvmArgs + listOf(
        "-DSIMULATION_MODE=$simulationMode",
        "-jar", workerJarPath.toString(),
        "--socket", paths.socketPath.toString(),
        "--ready", paths.readyPath.toString(),
        "--id", workerId,
      ) + mergedArgs.flatMap { (k, v) -> listOf(k, v) }

      val command = isolation.java(args)
      spawnProcess(command, config.extraEnv + launch.env)
      log.info("Worker $workerId is ready")
      workloadPidObserver?.addPid(pid!!)
      return paths.socketPath
    } catch (error: Throwable) {
      try {
        stop()
      } catch (cleanup: Throwable) {
        if (cleanup !== error) error.addSuppressed(cleanup)
      }
      throw error
    }
  }

  private fun linkJar(): Path {
    val target = paths.libDir.resolve("worker.jar")
    try {
      Files.createLink(target, jarPath)
    } catch (_: FileSystemException) {
      Files.copy(jarPath, target, StandardCopyOption.REPLACE_EXISTING)
    }
    return target
  }

  override suspend fun stop() = withContext(NonCancellable + Dispatchers.IO) {
    scope.cancel()
    if (!needsCleanup) return@withContext
    val running = process
    process = null

    log.info("Stopping worker $workerId")
    if (running != null) try {
      // Snapshot descendants before killing the wrapper. Once it dies we can no longer
      // walk down from it; on Linux the JVM child runs in its own PID namespace as a
      // direct fork-child of `unshare`, so killing the wrapper alone does NOT terminate
      // it on every kernel — `unshare --kill-child` is best-effort but PR_SET_PDEATHSIG
      // can be cleared by exec chains involving capability changes (seccomp-exec) or
      // pivot_root in the sandbox script. We capture PIDs now and force-kill them after.
      val descendants = running.descendants().toList()

      running.destroy()
      val waitResult = running.waitFor(5, TimeUnit.SECONDS)
      if (!waitResult) {
        running.destroyForcibly()
      }
      running.waitFor(2, TimeUnit.SECONDS)

      // Belt-and-suspenders: SIGKILL any captured descendants that survived the wrapper.
      for (handle in descendants) {
        if (handle.isAlive) {
          log.warn("Worker $workerId: descendant pid={} survived wrapper kill, sending SIGKILL", handle.pid())
          handle.destroyForcibly()
        }
      }
    } catch (e: Exception) {
      log.warn("Error stopping process for worker $workerId: ${e.message}")
    }

    var failure: Throwable? = null
    suspend fun cleanup(action: suspend () -> Unit) {
      try {
        action()
      } catch (error: Throwable) {
        val first = failure
        if (first == null) failure = error
        else if (first !== error) first.addSuppressed(error)
      }
    }
    if (isolationStarted) {
      cleanup { memoryFailure() }
      cleanup {
        isolation.close()
        isolationStarted = false
      }
    }
    cleanup { paths.delete() }
    pid?.let { stoppedPid ->
      cleanup {
        workloadPidObserver?.removePid(stoppedPid)
        pid = null
      }
    }
    failure?.let { throw it }
    needsCleanup = false
    log.info("Worker $workerId stopped")
  }

  override suspend fun wait(): Unit = withContext(Dispatchers.IO) {
    process?.waitFor() ?: throw IllegalStateException("Worker $workerId not started")
  }

  override fun memoryFailure(): WorkerMemoryLimitException? {
    val baseline = initialOomKills
    val current = isolation.oomKillCount()
    if (baseline != null && current != null && current > baseline) {
      if (memoryFailure == null) memoryFailure = WorkerMemoryLimitException()
    }
    return memoryFailure
  }

  override fun alive(): Boolean {
    val alive = process?.isAlive == true
    val stoppedPid = pid
    if (!alive && stoppedPid != null) workloadPidObserver?.let { runBlocking { it.removePid(stoppedPid) } }
    return alive
  }

  private suspend fun spawnProcess(command: List<String>, launchEnv: Map<String, String> = emptyMap()) {
    log.debug("Starting worker process: ${command.joinToString(" ")}")
    val running = withContext(Dispatchers.IO) {
      val pb = ProcessBuilder(command)
        .directory(paths.tmpDir.toFile())
        .redirectErrorStream(true)
      // Preserve only essential JVM and locale variables to avoid leaking host secrets.
      val keepVars = setOf("PATH", "HOME", "JAVA_HOME", "LANG", "LC_ALL", "TZ")
      pb.environment().keys.retainAll(keepVars)
      pb.environment().putAll(launchEnv)
      pb.environment()["TMPDIR"] = paths.tmpDir.toString()
      pb.start().also {
        process = it
        pid = it.pid()
      }
    }

    scope.launch {
      running.inputStream.bufferedReader().useLines { lines ->
        lines.forEach { line ->
          lastWorkerOutputNanos = System.nanoTime()
          // Logback's LogstashEncoder always opens with '{'; anything else is
          // user-emitted plan output, forwarded to the terminal in simulation
          // mode. The line is sanitized first to keep an attacker-controlled
          // plan from injecting terminal escape sequences (cursor moves, OSC
          // clipboard writes, fake prompts) into the user's TTY.
          if (simulationMode && !line.startsWith("{")) {
            TraceSink.emit(stripTerminalControls(line))
          }
          recentOutput.addLast(line)
          while (recentOutput.size > 20) recentOutput.pollFirst()
          forwardWorkerLog(workerId, line)
        }
      }
    }

    log.info("Started worker process $workerId (PID: ${running.pid()}, workDir: ${paths.workDir})")
    waitForReady(running)
  }

  // Wait on real startup progress rather than a flat deadline: a slow cold-start under load keeps
  // advancing CPU/output and is allowed to finish; only a dead or genuinely stalled worker fails.
  private suspend fun waitForReady(process: Process) {
    val startInstant = Instant.now()
    val monitor = StartupProgressMonitor(config.readyStallTimeout, config.readyMaxWait, System.nanoTime())
    while (!Files.exists(paths.readyPath)) {
      if (!process.isAlive) {
        memoryFailure()?.let { throw it }
        val tail = recentOutput.joinToString("\n")
        throw IllegalStateException(
          "Worker $workerId exited with code ${process.exitValue()} before becoming ready" +
            if (tail.isNotBlank()) "; recent output:\n$tail" else ""
        )
      }
      val reason = monitor.poll(System.nanoTime(), Duration.between(startInstant, Instant.now()), cpuNanosOf(process.toHandle()), lastWorkerOutputNanos)
      if (reason != null) {
        throw IllegalStateException("Worker $workerId failed to become ready: $reason")
      }
      delay(100)
    }
  }
}

// Process telemetry may disappear while the OS is starting or reaping a worker.
internal fun cpuNanosOf(process: ProcessHandle): Long? = try {
  process.info().totalCpuDuration().orElse(null)?.toNanos()
} catch (e: RuntimeException) {
  if (e is CancellationException) throw e
  null
}
