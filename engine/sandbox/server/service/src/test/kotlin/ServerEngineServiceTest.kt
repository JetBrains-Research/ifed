package org.jetbrains.ifed.engine.sandbox.server.service

import com.google.protobuf.ByteString
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertNotNull
import java.nio.file.Path
import kotlin.test.assertTrue

class ServerEngineServiceTest {

  private fun service() = ServerEngineService(tffBatchSize = 1)

  private fun request(
    engineType: String,
    commandType: CommandType,
    payload: ByteArray = ByteArray(0),
  ): ExecuteRequest = ExecuteRequest.newBuilder()
    .setEngineType(engineType)
    .setCommandType(commandType)
    .setPayload(ByteString.copyFrom(payload))
    .build()

  private fun serviceWithPytorch() = ServerEngineService(
    tffBatchSize = 1,
    pytorchVenvPath = Path.of(System.getProperty("pytorch.test.venv")),
  )

  @Test
  fun `ServerEngineService can be instantiated`() {
    assertDoesNotThrow { service() }
  }

  @Test
  fun `KOTLIN engine type is reachable and returns error for empty payload`() = runTest {
    val svc = service()
    val req = request(ExecutionEngineType.KOTLIN.name, CommandType.CT_INIT)
    val response = svc.execute(req)
    assertTrue(
      response.error.isNotEmpty(),
      "Expected a decode error captured in response.error, but error was empty",
    )
  }

  @Test
  fun `TFF engine type is reachable and returns error for empty payload`() = runTest {
    val svc = service()
    val req = request(ExecutionEngineType.TFF.name, CommandType.CT_INIT)
    val response = svc.execute(req)
    assertTrue(
      response.error.isNotEmpty(),
      "Expected a decode error captured in response.error for TFF with empty payload",
    )
  }

  @Test
  fun `PYTORCH engine type is reachable and returns error for empty payload when bridge is available`() = runTest {
    val svc = serviceWithPytorch()
    val req = request(ExecutionEngineType.PYTORCH.name, CommandType.CT_INIT)
    val response = svc.execute(req)
    assertTrue(
      response.error.isNotEmpty(),
      "Expected an error in response for PYTORCH with empty payload, but error was empty",
    )
  }

  @Test
  fun `unknown engine type returns error in response`() = runTest {
    val svc = service()
    val req = request("NONEXISTENT_ENGINE", CommandType.CT_INIT)
    val response = svc.execute(req)
    assertTrue(
      response.error.isNotEmpty(),
      "Expected an error for unknown engine type but response.error was empty",
    )
    assertTrue(
      response.error.contains("NONEXISTENT_ENGINE", ignoreCase = true) ||
        response.error.contains("IllegalArgumentException", ignoreCase = true),
      "Error message should mention the unknown engine type or exception class, got: ${response.error}",
    )
  }

  @Test
  fun `UNKNOWN enum value for engine type returns error in response`() = runTest {
    val svc = service()
    val req = request(ExecutionEngineType.UNKNOWN.name, CommandType.CT_INIT)
    val response = svc.execute(req)
    assertTrue(
      response.error.isNotEmpty(),
      "Expected an error for UNKNOWN engine type but response.error was empty",
    )
  }

  @Test
  fun `CT_FEDERATE command type on server engine returns error in response`() = runTest {
    val svc = service()
    val req = request(ExecutionEngineType.KOTLIN.name, CommandType.CT_FEDERATE)
    val response = svc.execute(req)
    assertTrue(
      response.error.isNotEmpty(),
      "Expected an error for CT_FEDERATE on server engine but response.error was empty",
    )
    assertTrue(
      response.error.contains("Federate", ignoreCase = true) ||
        response.error.contains("not supported", ignoreCase = true) ||
        response.error.contains("IllegalArgumentException", ignoreCase = true),
      "Error should mention federate not being supported, got: ${response.error}",
    )
  }

  @Test
  fun `CT_UNDEFINED command type returns error in response`() = runTest {
    val svc = service()
    val req = request(ExecutionEngineType.KOTLIN.name, CommandType.CT_UNDEFINED)
    val response = svc.execute(req)
    assertTrue(
      response.error.isNotEmpty(),
      "Expected an error for CT_UNDEFINED command type but response.error was empty",
    )
  }

  @Test
  fun `execute always returns a non-null response object`() = runTest {
    val svc = service()
    val req = request(ExecutionEngineType.KOTLIN.name, CommandType.CT_INIT)
    val response = svc.execute(req)
    assertNotNull(response, "execute() must always return a non-null response")
  }

  @Test
  fun `execute never throws - all errors are captured in response error field`() = runTest {
    val svc = service()
    val requests = listOf(
      request("BADTYPE", CommandType.CT_INIT),
      request(ExecutionEngineType.KOTLIN.name, CommandType.CT_UNDEFINED),
      request(ExecutionEngineType.TFF.name, CommandType.CT_FEDERATE),
    )

    for (req in requests) {
      val response = svc.execute(req)
      assertNotNull(
        response,
        "execute() must not return null for request with engineType=${req.engineType} commandType=${req.commandType}",
      )
      assertTrue(
        response.error.isNotEmpty(),
        "Expected non-empty error for bad request engineType=${req.engineType} commandType=${req.commandType}",
      )
    }
  }
}
