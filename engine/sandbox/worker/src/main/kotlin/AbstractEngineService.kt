package org.jetbrains.ifed.engine.sandbox.worker

import com.google.protobuf.ByteString
import org.jetbrains.ifed.engine.sandbox.common.extractErrorMessage
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt

abstract class AbstractEngineService : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
  override suspend fun execute(request: ExecuteRequest): ExecuteResponse = try {
    val responsePayload = handle(request)
    if (responsePayload.isEmpty()) {
      ExecuteResponse.getDefaultInstance()
    } else {
      ExecuteResponse.newBuilder().setPayload(ByteString.copyFrom(responsePayload)).build()
    }
  } catch (e: Exception) {
    val message = extractErrorMessage(e)
    ExecuteResponse.newBuilder().setError(message).build()
  }

  protected abstract suspend fun handle(request: ExecuteRequest): ByteArray
}
