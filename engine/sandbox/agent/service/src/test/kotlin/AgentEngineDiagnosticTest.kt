package org.jetbrains.ifed.engine.sandbox.agent.service

import com.google.protobuf.ByteString
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.engine.api.agent.*
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

@OptIn(ExperimentalSerializationApi::class)
class AgentEngineDiagnosticTest {
  private class FakeEngines : AgentEngineFactory {
    val devices = mutableListOf<String?>()
    override suspend fun start() {}
    override fun close() {}
    override fun create(type: ExecutionEngineType) = object : AgentEngine {
      override suspend fun federate(ctx: FederateContext) {
        val bytes = if (type == ExecutionEngineType.KOTLIN) byteArrayOf(8, 2) else {
          devices.add(ctx.device)
          byteArrayOf(1)
        }
        Files.write(Path.of(ctx.output), bytes)
      }
    }
  }

  private fun request(probe: DiagnosticProbe): ExecuteRequest = ExecuteRequest.newBuilder()
    .setCommandType(CommandType.CT_DIAGNOSE)
    .setPayload(ByteString.copyFrom(ProtoBuf.encodeToByteArray(serializer<DiagnoseRequest>(), DiagnoseRequest("Diag", "v1", probe))))
    .build()

  @Test
  fun `CPU probe explicitly uses CPU and never touches GPU detection`() = runTest {
    val engines = FakeEngines()
    val service = AgentEngineService(engines) { error("GPU detection must not run") }
    val response = service.execute(request(DiagnosticProbe.CPU))
    assertEquals("", response.error)
    val result = ProtoBuf.decodeFromByteArray(serializer<DiagnoseResponse>(), response.payload.toByteArray())
    assertTrue(result.engines.all { it.available })
    assertEquals(listOf<String?>("cpu"), engines.devices)
    assertNull(result.gpuAvailable)
  }

  @Test
  fun `GPU probe passes the detected device explicitly`() = runTest {
    for (device in listOf("cuda", "mps")) {
      val engines = FakeEngines()
      val service = AgentEngineService(engines) { DetectedGpu(device, "Test GPU") }
      val response = service.execute(request(DiagnosticProbe.GPU))
      assertEquals("", response.error)
      val result = ProtoBuf.decodeFromByteArray(serializer<DiagnoseResponse>(), response.payload.toByteArray())
      assertEquals(true, result.gpuAvailable)
      assertEquals(device, result.gpuDevice)
      assertEquals(listOf<String?>(device), engines.devices)
      assertTrue(result.engines.isEmpty())
    }
  }

  @Test
  fun `absent GPU does not attempt training`() = runTest {
    val engines = FakeEngines()
    val response = AgentEngineService(engines) { null }.execute(request(DiagnosticProbe.GPU))
    val result = ProtoBuf.decodeFromByteArray(serializer<DiagnoseResponse>(), response.payload.toByteArray())
    assertEquals(false, result.gpuAvailable)
    assertTrue(engines.devices.isEmpty())
  }
}
