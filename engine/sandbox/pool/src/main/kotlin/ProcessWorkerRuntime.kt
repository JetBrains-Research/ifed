package org.jetbrains.ifed.engine.sandbox.pool

import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.logstash.logback.marker.Markers
import org.jetbrains.ifed.engine.api.server.LaunchConfig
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
import java.util.concurrent.TimeUnit

data class ProcessWorkerRuntimeConfig(
  val jvmArgs: List<String> = emptyList(),
  val extraArgs: List<String> = emptyList(),
  val extraEnv: Map<String, String> = emptyMap(),
)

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

  private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
  override val workerId: String = UUID.randomUUID().toString()
  private val paths = WorkerPaths(workerId)
  private val isolation = isolationFactory.create(workerId)

  @Volatile
  private var process: Process? = null

  @Volatile
  private var pid: Long? = null
  private val simulationMode = System.getProperty("SIMULATION_MODE")?.toBoolean() ?: false

  override suspend fun start(launch: LaunchConfig?): Path {
    if (process != null) return paths.socketPath
    paths.create()
    val workerJarPath = linkJar()
    isolation.setup()
    val args = config.jvmArgs + listOf(
      "-DSIMULATION_MODE=$simulationMode",
      "-jar", workerJarPath.toString(),
      "--socket", paths.socketPath.toString(),
      "--ready", paths.readyPath.toString(),
      "--id", workerId,
    ) + filterStaticArgs(config.extraArgs, launch) + (launch?.extraArgs ?: emptyList())

    val command = isolation.java(args)
    process = spawnProcess(command, launch?.extraEnv ?: emptyMap())
    log.info("Worker $workerId is ready")
    workloadPidObserver?.addPid(pid!!)
    return paths.socketPath
  }

  // When launch overrides a flag (e.g. --venv-dir), drop it from static args
  private fun filterStaticArgs(static: List<String>, launch: LaunchConfig?): List<String> {
    if (launch == null) return static
    val overriddenFlags = launch.extraArgs.filter { it.startsWith("--") }.toSet()
    val result = mutableListOf<String>()
    var i = 0
    while (i < static.size) {
      if (static[i] in overriddenFlags && i + 1 < static.size && !static[i + 1].startsWith("--")) {
        i += 2
      } else {
        result.add(static[i])
        i++
      }
    }
    return result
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

  override suspend fun stop() = withContext(Dispatchers.IO) {
    val running = process
    process = null
    if (running == null) return@withContext

    log.info("Stopping worker $workerId")
    try {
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

    scope.cancel()
    isolation.close()
    paths.delete()
    log.info("Worker $workerId stopped")
    workloadPidObserver?.removePid(pid!!)
  }

  override suspend fun wait(): Unit = withContext(Dispatchers.IO) {
    process?.waitFor() ?: throw IllegalStateException("Worker $workerId not started")
  }

  override fun alive(): Boolean {
    val alive = process?.isAlive == true
    if (!alive) workloadPidObserver?.let { runBlocking { it.removePid(pid ?: 0) } }
    return alive
  }

  private suspend fun spawnProcess(command: List<String>, launchEnv: Map<String, String> = emptyMap()): Process {
    log.debug("Starting worker process: ${command.joinToString(" ")}")
    val running = withContext(Dispatchers.IO) {
      val pb = ProcessBuilder(command)
        .directory(paths.tmpDir.toFile())
        .redirectErrorStream(true)
      // Clear inherited environment to prevent secret leakage (VULN-2).
      // Only preserve variables essential for JVM and locale operation.
      val keepVars = setOf("PATH", "HOME", "JAVA_HOME", "LANG", "LC_ALL", "TZ")
      pb.environment().keys.retainAll(keepVars)
      pb.environment().putAll(config.extraEnv)
      pb.environment().putAll(launchEnv)
      pb.environment()["TMPDIR"] = paths.tmpDir.toString()
      pb.start()
    }

    val logJob = scope.launch {
      running.inputStream.bufferedReader().useLines { lines ->
        lines.forEach { line ->
          // Logback's LogstashEncoder always opens with '{'; anything else is
          // user-emitted plan output, forwarded to the terminal in simulation
          // mode. The line is sanitized first to keep an attacker-controlled
          // plan from injecting terminal escape sequences (cursor moves, OSC
          // clipboard writes, fake prompts) into the user's TTY.
          if (simulationMode && !line.startsWith("{")) {
            TraceSink.emit(stripTerminalControls(line))
          }
          forwardWorkerLog(workerId, line)
        }
      }
    }

    log.info("Started worker process $workerId (PID: ${running.pid()}, workDir: ${paths.workDir})")
    try {
      waitForReady(running)
    } catch (e: Exception) {
      running.destroyForcibly()
      logJob.cancel()
      throw e
    }

    pid = running.pid()
    return running
  }

  private suspend fun waitForReady(process: Process) {
    val maxWaitTime = Duration.ofSeconds(30)
    val startTime = Instant.now()
    while (!Files.exists(paths.readyPath)) {
      if (!process.isAlive) {
        throw RuntimeException(
          "Worker $workerId exited with code ${process.exitValue()} before becoming ready"
        )
      }
      if (Instant.now().minus(maxWaitTime) > startTime) {
        throw RuntimeException("Worker $workerId failed to become ready within $maxWaitTime")
      }
      delay(100)
    }
  }
}
