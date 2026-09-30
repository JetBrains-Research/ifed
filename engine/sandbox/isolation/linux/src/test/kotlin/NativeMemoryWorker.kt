package org.jetbrains.ifed.engine.sandbox.isolation.linux

import com.google.protobuf.ByteString
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.engine.api.common.ExecutionStage
import org.jetbrains.ifed.engine.sandbox.worker.CoreWorkerRuntime
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.ExecutionEvent
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt
import sun.misc.Unsafe
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

object NativeMemoryWorker {
  @JvmStatic
  fun main(args: Array<String>) = runBlocking {
    val options = args.toList().chunked(2).associate { it[0] to it[1] }
    check(java.lang.Boolean.getBoolean("ifed.worker.memoryLimitEnforced"))
    val processIdentity = UUID.randomUUID().toString()
    val service = object : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
      override fun executeTracked(request: ExecuteRequest) = flow {
        emit(ExecutionEvent.newBuilder().setStage(ExecutionStage.SOURCE_PREPARATION.name).build())
        if (request.payload.toStringUtf8() == "oom") exhaustNativeMemory()
        emit(ExecutionEvent.newBuilder().setResult(ExecuteResponse.newBuilder()
          .setPayload(ByteString.copyFromUtf8(processIdentity))).build())
      }
    }
    CoreWorkerRuntime(Path.of(options.getValue("--socket")), options.getValue("--id"), service).use { runtime ->
      runtime.start()
      Files.createFile(Path.of(options.getValue("--ready")))
      runtime.wait()
    }
  }

  private suspend fun exhaustNativeMemory() {
    val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").let { field ->
      field.isAccessible = true
      field.get(null) as Unsafe
    }
    val allocations = mutableListOf<Long>()
    try {
      repeat(96) {
        val size = 8L * 1024 * 1024
        val address = unsafe.allocateMemory(size)
        allocations.add(address)
        // Touch every page so the kernel charges resident native memory to the worker.
        unsafe.setMemory(address, size, 1.toByte())
        delay(10)
      }
      error("Worker survived 768 MiB of native allocations under a 512 MiB total limit")
    } finally {
      allocations.forEach(unsafe::freeMemory)
    }
  }
}
