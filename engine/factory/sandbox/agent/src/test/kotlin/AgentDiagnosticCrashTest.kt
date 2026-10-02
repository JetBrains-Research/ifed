package org.jetbrains.ifed.engine.factory.sandbox.agent

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.engine.api.agent.*
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import org.jetbrains.ifed.engine.sandbox.pool.*
import org.jetbrains.ifed.engine.sandbox.worker.AbstractEngineService
import org.jetbrains.ifed.engine.sandbox.worker.CoreWorkerRuntime
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import kotlin.test.*

@OptIn(ExperimentalSerializationApi::class)
object DiagnosticCrashWorker {
  @JvmStatic
  fun main(args: Array<String>) = runBlocking {
    val options = args.toList().chunked(2).associate { it[0] to it[1] }
    val trace = Path.of(options.getValue("--trace"))
    val service = object : AbstractEngineService() {
      override suspend fun handle(request: ExecuteRequest): ByteArray {
        val probe = ProtoBuf.decodeFromByteArray(serializer<DiagnoseRequest>(), request.payload.toByteArray()).probe
        Files.writeString(trace, "${ProcessHandle.current().pid()}:$probe\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        if (probe == DiagnosticProbe.GPU) Runtime.getRuntime().halt(137)
        return ProtoBuf.encodeToByteArray(serializer<DiagnoseResponse>(), DiagnoseResponse(
          engines = listOf(DiagnoseResult("KOTLIN", true), DiagnoseResult("PYTORCH", true)), sandboxHeapMb = 256,
        ))
      }
    }
    CoreWorkerRuntime(Path.of(options.getValue("--socket")), options.getValue("--id"), service).use {
      it.start()
      Files.createFile(Path.of(options.getValue("--ready")))
      it.wait()
    }
  }
}

@Tag("sandbox")
class AgentDiagnosticCrashTest {
  @Test
  fun `abrupt GPU process death preserves CPU and later probes recover`(@TempDir dir: Path) = runBlocking {
    val trace = dir.resolve("probes")
    val jar = Files.createFile(dir.resolve("unused.jar"))
    val isolation = object : ProcessIsolationFactory {
      override fun create(workerId: String) = object : ProcessIsolation {
        override fun setup() {}
        override fun close() {}
        override fun java(args: List<String>): List<String> = listOf(
          Path.of(System.getProperty("java.home"), "bin/java").toString(),
          "-Xmx128m", "-cp", System.getProperty("java.class.path"), DiagnosticCrashWorker::class.java.name,
        ) + args.drop(args.indexOf("--socket"))
      }
    }
    val runtimes = object : WorkerRuntimeFactory {
      override fun create() = ProcessWorkerRuntime(
        ProcessWorkerRuntimeConfig(args = mapOf("--trace" to trace.toString())), jar, isolation,
      )
    }
    WorkerPool(WorkerPoolConfig(1, Duration.ofMinutes(1)), runtimes).use { pool ->
      pool.start()
      repeat(2) {
        val result = AgentDiagnostics(pool).run("Diag", "v1")
        assertTrue(result.engines.all { it.available })
        assertEquals(256, result.sandboxHeapMb)
        assertEquals(false, result.gpuAvailable)
        assertNull(result.gpuDevice)
        assertEquals("GPU diagnostic failed.", result.gpuError)
      }
    }
    val calls = Files.readAllLines(trace).map { it.split(":") }
    assertEquals(listOf("CPU", "GPU", "CPU", "GPU"), calls.map { it[1] })
    assertEquals(4, calls.map { it[0] }.distinct().size)
    for (call in calls) assertFalse(ProcessHandle.of(call[0].toLong()).map { it.isAlive }.orElse(false))
  }
}
