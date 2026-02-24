package org.jetbrains.ifed.engine.sandbox.worker

import org.jetbrains.ifed.engine.sandbox.common.extractErrorMessage
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt

abstract class AbstractEngineService : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
  override suspend fun execute(request: ExecuteRequest): ExecuteResponse = try {
    handle(request)
    ExecuteResponse.getDefaultInstance()
  } catch (e: Exception) {
    val message = extractErrorMessage(e)
    ExecuteResponse.newBuilder().setError(message).build()
  }

  protected abstract suspend fun handle(request: ExecuteRequest)
}
