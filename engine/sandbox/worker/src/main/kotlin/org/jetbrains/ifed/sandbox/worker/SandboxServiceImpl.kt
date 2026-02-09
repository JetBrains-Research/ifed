package org.jetbrains.ifed.sandbox.worker

import org.jetbrains.ifed.sandbox.*
import java.nio.file.Path

class SandboxServiceImpl(private val workDir: Path) : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
  override suspend fun execute(request: ExecuteRequest): ExecuteResponse = ExecuteResponse.getDefaultInstance()
}
