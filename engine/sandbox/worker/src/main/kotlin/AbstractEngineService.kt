package org.jetbrains.ifed.engine.sandbox.worker

import com.google.protobuf.ByteString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.engine.api.common.*
import org.jetbrains.ifed.sandbox.ExecutionEvent
import org.jetbrains.ifed.sandbox.FailureDetail
import org.jetbrains.ifed.engine.sandbox.common.extractErrorMessage
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.jetbrains.ifed.sandbox.ExecuteResponse
import org.jetbrains.ifed.sandbox.SandboxEngineGrpcKt

abstract class AbstractEngineService : SandboxEngineGrpcKt.SandboxEngineCoroutineImplBase() {
  override fun executeTracked(request: ExecuteRequest): Flow<ExecutionEvent> = channelFlow {
    var stage = ExecutionStage.STARTING
    val context = ExecutionProgress.context {
      if (stage == it) return@context
      stage = it
      trySend(ExecutionEvent.newBuilder().setStage(it.name).build())
    }
    send(ExecutionEvent.newBuilder().setStage(stage.name).build())
    val warnings = WarningCollector()
    val result = try {
      withContext(context + ExecutionWarnings.context(warnings)) {
        ExecuteResponse.newBuilder().setPayload(ByteString.copyFrom(handle(request)))
          .setWarningsJson(encodeWarnings(warnings.snapshot())).build()
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      if (e is Error && e !is OutOfMemoryError) throw e
      val detail = e.diagnosedFailure()
      val reason = detail?.reason ?: when (e) {
        is OutOfMemoryError -> FailureReason.ALLOCATION_FAILED
        is IllegalArgumentException -> FailureReason.INVALID_CONFIGURATION
        else -> FailureReason.UNKNOWN
      }
      ExecuteResponse.newBuilder().setFailure(FailureDetail.newBuilder()
        .setReason(reason.name).setContextJson(encodeFailureContext(detail?.context)).setStage((detail?.stage?.takeUnless { it == ExecutionStage.UNKNOWN } ?: stage).name)).build()
    }
    send(ExecutionEvent.newBuilder().setResult(result).build())
  }.buffer(Channel.BUFFERED)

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
