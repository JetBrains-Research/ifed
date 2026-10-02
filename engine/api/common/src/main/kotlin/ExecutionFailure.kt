package org.jetbrains.ifed.engine.api.common

import kotlinx.coroutines.asContextElement

enum class ExecutionStage(val description: String) {
  UNKNOWN("Unknown"),
  PLAN_DOWNLOAD("Plan download"),
  INPUT_STATE_DOWNLOAD("Input state download"),
  RESULT_UPLOAD("Result upload"),
  STARTING("Worker startup"),
  PLAN_LOADING("Plan loading"),
  DATASET_MATERIALIZATION("Dataset preparation"),
  MODEL_LOADING("Model loading"),
  STATE_LOADING("Input state loading"),
  DATASET_LOADING("Dataset loading"),
  SOURCE_PREPARATION("Source preparation"),
  FEDERATION("Federation"),
  TRAINING("Training"),
  EVALUATION("Evaluation"),
  OUTPUT_SERIALIZATION("Output serialization"),
}

enum class FailureReason(val description: String, val hint: String) {
  UNKNOWN("The failure cause is unknown.", "Inspect local agent diagnostics."),
  ARTIFACT_CONNECTION_FAILED("Communication with artifact storage failed.", ""),
  ARTIFACT_TIMEOUT("The artifact transfer timed out.", ""),
  ARTIFACT_ACCESS_DENIED("Artifact storage denied access.", ""),
  ARTIFACT_NOT_FOUND("The artifact was not found in storage.", ""),
  ARTIFACT_STORAGE_UNAVAILABLE("Artifact storage was unavailable.", ""),
  ARTIFACT_RATE_LIMITED("Artifact storage limited the request rate.", ""),
  ARTIFACT_CHECKSUM_MISMATCH("The artifact checksum did not match.", ""),
  ARTIFACT_LOCAL_IO_FAILED("A local artifact file could not be read or written.", ""),
  ARTIFACT_TRANSFER_FAILED("The artifact transfer failed for an unclassified reason.", ""),
  MODEL_CONTRACT_INVALID("The model is missing a required execution method.", "Recompile the plan with a compatible SDK."),
  MPS_DTYPE_UNSUPPORTED("A tensor dtype is unsupported on MPS.", ""),
  GPU_UNAVAILABLE("The required GPU backend is unavailable.", ""),
  INVALID_CONFIGURATION("Task configuration is invalid.", "Check the task configuration and input contract."),
  SOURCE_EMPTY("Source output has no records.", "Check source filtering and dataset availability on this agent."),
  SOURCE_RANK_INVALID("A source output tensor has no row dimension.", "Return tensors with a leading row dimension from source()."),
  INSUFFICIENT_ROWS_FOR_HOLDOUT("Source output cannot form nonempty training and holdout partitions.", "Provide more source records or adjust the holdout fraction."),
  SOURCE_ROW_COUNT_MISMATCH("Source outputs have inconsistent row counts.", "Ensure all source outputs describe the same records."),
  TOKENIZER_CONFIG_INVALID("Tokenizer configuration is invalid.", "Check the tokenizer configuration and required padding token."),
  TOKENIZER_INPUT_INVALID("Tokenizer input is invalid.", "Check tokenizer input types and UTF-8 encoding."),
  TOKENIZER_ENCODING_FAILED("The tokenizer could not encode its input.", "Check tokenizer compatibility and input preparation."),
  TOKENIZER_INTERNAL_ERROR("The tokenizer failed internally.", "Check local diagnostics and the installed agent build."),
  DATASET_FIELD_INVALID("A dataset field does not match the task schema.", "Check the declared field type and shape."),
  DATASET_TENSOR_INVALID("A dataset tensor is unsupported.", "Use dense CPU tensors with resolved views."),
  DATASET_STORAGE_INVALID("Dataset tensor storage is invalid.", "Check dataset tensor construction."),
  DATASET_MASK_INVALID("A dataset mask is invalid.", "Use a boolean mask matching the dataset rows."),
  DATASET_INDEX_INVALID("A dataset row index is out of range.", "Check dataset indexing and joins."),
  DATASET_MEMORY_LIMIT("Dataset preparation exceeded its memory budget.", "Reduce the dataset slice or increase the agent total memory limit."),
  DATASET_SIZE_LIMIT("Dataset dimensions exceed supported sizes.", "Reduce the dataset slice or field dimensions."),
  ALLOCATION_FAILED("A memory allocation failed.", "Reduce the batch or dataset size and check available memory."),
  WORKER_OOM_KILLED("The worker exceeded its enforced memory limit.", "Reduce task memory use or increase the agent total memory limit."),
  WORKER_EXIT_UNKNOWN("The worker stopped without a confirmed cause.", "Inspect local process and operating system diagnostics."),
  WORKER_CONNECTION_LOST("Communication with the worker failed.", "Inspect local worker diagnostics."),
  EXECUTION_DEADLINE_EXCEEDED("Worker execution exceeded its deadline.", "Reduce task work or check the execution timeout."),
}

interface DiagnosedFailure {
  val reason: FailureReason
  val stage: ExecutionStage
  val context: FailureContext? get() = null
}

class ExecutionFailure(
  override val reason: FailureReason,
  override val stage: ExecutionStage,
  cause: Throwable? = null,
  override val context: FailureContext? = null,
) : RuntimeException(reason.description, cause), DiagnosedFailure

fun Throwable.diagnosedFailure(): DiagnosedFailure? =
  generateSequence(this) { it.cause }.take(16).filterIsInstance<DiagnosedFailure>().firstOrNull()

object ExecutionProgress {
  private val observer = ThreadLocal<((ExecutionStage) -> Unit)?>()

  fun context(report: (ExecutionStage) -> Unit) = observer.asContextElement(report)

  fun report(stage: ExecutionStage) { observer.get()?.invoke(stage) }
}
