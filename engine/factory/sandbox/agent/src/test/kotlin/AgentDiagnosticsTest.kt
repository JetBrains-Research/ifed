package org.jetbrains.ifed.engine.factory.sandbox.agent

import kotlinx.coroutines.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.engine.api.agent.*
import org.jetbrains.ifed.engine.api.server.LaunchConfig
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntime
import org.jetbrains.ifed.engine.sandbox.api.WorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPool
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.engine.sandbox.worker.AbstractEngineService
import org.jetbrains.ifed.engine.sandbox.worker.CoreWorkerRuntime
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalSerializationApi::class)
class AgentDiagnosticsTest {
  private val cpu = DiagnoseResponse(
    engines = listOf(DiagnoseResult("KOTLIN", true), DiagnoseResult("PYTORCH", true)),
    sandboxHeapMb = 256, sandboxMemoryLimitMb = 1024, sandboxDirectMemoryMb = 64,
    sandboxMaterializationMb = 128, sandboxMemoryLimitEnforced = false,
  )

  private class Fixture(dir: Path, private val respond: suspend (DiagnoseRequest) -> DiagnoseResponse) : AutoCloseable {
    var starts = 0
    var stops = 0
    val requests = mutableListOf<DiagnoseRequest>()
    private val service = object : AbstractEngineService() {
      override suspend fun handle(request: ExecuteRequest): ByteArray {
        val probe = ProtoBuf.decodeFromByteArray(serializer<DiagnoseRequest>(), request.payload.toByteArray())
        requests.add(probe)
        return ProtoBuf.encodeToByteArray(serializer<DiagnoseResponse>(), respond(probe))
      }
    }
    private val core = CoreWorkerRuntime(dir.resolve("diag.sock"), "diagnostics", service)
    private val runtime = object : WorkerRuntime by core {
      override suspend fun start(launch: LaunchConfig): Path { starts++; return core.start(launch) }
      override suspend fun stop() { stops++; core.stop() }
    }
    val pool = WorkerPool(
      WorkerPoolConfig(1, Duration.ofMinutes(1)),
      object : WorkerRuntimeFactory { override fun create() = runtime },
    )
    override fun close() = pool.close()
  }

  @Test
  fun `CPU and GPU run in fresh processes and merge only GPU capabilities`(@TempDir dir: Path) = runBlocking {
    Fixture(dir) { request ->
      if (request.probe == DiagnosticProbe.CPU) cpu
      else DiagnoseResponse(gpuAvailable = true, gpuDevice = "mps", gpuName = "Test GPU", sandboxHeapMb = 1)
    }.use { fixture ->
      fixture.pool.start()
      val result = AgentDiagnostics(fixture.pool).run("Diag", "version")
      assertEquals(cpu.copy(gpuAvailable = true, gpuDevice = "mps", gpuName = "Test GPU"), result)
      assertEquals(listOf(DiagnosticProbe.CPU, DiagnosticProbe.GPU), fixture.requests.map { it.probe })
      assertTrue(fixture.requests.all { it.datasetName == "Diag" && it.datasetVersion == "version" })
      assertEquals(2, fixture.starts)
      assertEquals(1, fixture.stops)
    }
  }

  @Test
  fun `GPU allocation and detection errors preserve CPU without leaking error text`(@TempDir dir: Path) = runBlocking {
    for (message in listOf("CUDA out of memory at /private/data", "device detection failed: private host")) {
      Fixture(dir) { request ->
        if (request.probe == DiagnosticProbe.CPU) cpu else throw IllegalStateException(message)
      }.use { fixture ->
        fixture.pool.start()
        val result = AgentDiagnostics(fixture.pool).run("Diag", "version")
        assertEquals(cpu.copy(gpuAvailable = false, gpuError = "GPU diagnostic failed."), result)
      }
    }
  }

  @Test
  fun `missing GPU leaves CPU available`(@TempDir dir: Path) = runBlocking {
    Fixture(dir) { request ->
      if (request.probe == DiagnosticProbe.CPU) cpu else DiagnoseResponse(gpuAvailable = false)
    }.use { fixture ->
      fixture.pool.start()
      assertEquals(cpu.copy(gpuAvailable = false), AgentDiagnostics(fixture.pool).run("Diag", "version"))
    }
  }

  @Test
  fun `failed CPU skips GPU probe`(@TempDir dir: Path) = runBlocking {
    val unavailable = cpu.copy(engines = listOf(DiagnoseResult("KOTLIN", true), DiagnoseResult("PYTORCH", false)))
    Fixture(dir) { unavailable }.use { fixture ->
      fixture.pool.start()
      assertEquals(unavailable.copy(gpuAvailable = false), AgentDiagnostics(fixture.pool).run("Diag", "version"))
      assertEquals(listOf(DiagnosticProbe.CPU), fixture.requests.map { it.probe })
    }
  }

  @Test
  fun `GPU deadline preserves CPU and allows subsequent diagnostics`(@TempDir dir: Path) = runBlocking {
    Fixture(dir) { request ->
      if (request.probe == DiagnosticProbe.CPU) cpu else { delay(10.seconds); DiagnoseResponse(gpuAvailable = true) }
    }.use { fixture ->
      fixture.pool.start()
      val diagnostics = AgentDiagnostics(fixture.pool, probeTimeout = 1.seconds)
      repeat(2) {
        assertEquals(cpu.copy(gpuAvailable = false, gpuError = "GPU diagnostic timed out."), diagnostics.run("Diag", "version"))
      }
    }
  }

  @Test
  fun `CPU deadline does not advertise unverified availability`(@TempDir dir: Path) = runBlocking {
    Fixture(dir) { awaitCancellation() }.use { fixture ->
      fixture.pool.start()
      val failure = assertFailsWith<IllegalStateException> {
        AgentDiagnostics(fixture.pool, probeTimeout = 1.seconds).run("Diag", "version")
      }
      assertEquals("CPU diagnostics timed out", failure.message)
      assertTrue(fixture.requests.none { it.probe == DiagnosticProbe.GPU })
    }
  }

  @Test
  fun `caller cancellation during GPU probe is not converted to availability`(@TempDir dir: Path) = runBlocking {
    val gpuEntered = CompletableDeferred<Unit>()
    Fixture(dir) { request ->
      if (request.probe == DiagnosticProbe.CPU) cpu else { gpuEntered.complete(Unit); awaitCancellation() }
    }.use { fixture ->
      fixture.pool.start()
      val diagnostic = async { AgentDiagnostics(fixture.pool).run("Diag", "version") }
      withTimeout(10.seconds) { gpuEntered.await() }
      diagnostic.cancel()
      assertFailsWith<CancellationException> { diagnostic.await() }
      diagnostic.join()
      assertEquals(2, fixture.stops)
    }
  }
}
