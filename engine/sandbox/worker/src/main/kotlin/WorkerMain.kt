package org.jetbrains.ifed.engine.sandbox.worker

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import org.jetbrains.ifed.engine.sandbox.isolation.api.WorkerHardening
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.Properties
import kotlin.io.path.createFile
import kotlin.system.exitProcess

private val SAFE_PROPERTIES = setOf(
  "os.name",
  "os.arch",
  "os.version",
  // Chronicle uses this value to select 64-bit memory access.
  "sun.arch.data.model",
  "com.ibm.vm.bitmode",
  "file.separator",
  "path.separator",
  "line.separator",
  "file.encoding",
  "user.dir",
  "java.io.tmpdir",
  "chronicle.analytics.disable",
  "java.version",
  "java.vendor",
  "java.vm.name",
  "java.vm.version",
  "java.specification.version",
  "SIMULATION_MODE",
  "ifed.worker.memoryLimitMb",
  "ifed.worker.directMemoryLimitMb",
  "ifed.worker.materializationLimitBytes",
  "ifed.worker.memoryLimitEnforced",
)

internal fun sanitizeSystemProperties(properties: Properties = System.getProperties()) {
  val keys = properties.stringPropertyNames().toSet()
  for (key in keys) {
    if (key !in SAFE_PROPERTIES) {
      properties.remove(key)
    }
  }
}

suspend fun workerMain(
  name: String,
  socketPath: String,
  readyPath: String,
  workerId: String,
  service: SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase,
  hardening: WorkerHardening,
  scope: CoroutineScope,
) {
  val log = LoggerFactory.getLogger(name)
  log.info("Starting $name")
  val core = CoreWorkerRuntime(Path.of(socketPath), workerId, service)
  val shutdown = CompletableDeferred<Unit>()
  Runtime.getRuntime().addShutdownHook(Thread { shutdown.complete(Unit) })
  try {
    core.start()
    hardening.harden()
    sanitizeSystemProperties()
    Path.of(readyPath).createFile()
    log.info("Worker hardened: seccomp locked, properties sanitized")
    val waiting = scope.async { core.wait() }
    select<Unit> {
      shutdown.onAwait { waiting.cancel() }
      waiting.onJoin { }
    }
  } catch (e: Exception) {
    log.error("Failed to start $name: ${e.message}", e)
    exitProcess(1)
  } finally {
    core.stop()
  }
}
