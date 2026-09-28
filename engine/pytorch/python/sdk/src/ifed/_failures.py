"""Closed, privacy-safe agent failure catalog; checked against the JVM catalog in tests."""

REASONS = {
  'UNKNOWN': ('The failure cause is unknown.', 'Inspect local agent diagnostics.'),
  'MODEL_CONTRACT_INVALID': ('The model is missing a required execution method.', 'Recompile the plan with a compatible SDK.'),
  'INVALID_CONFIGURATION': ('Task configuration is invalid.', 'Check the task configuration and input contract.'),
  'SOURCE_ROW_COUNT_MISMATCH': ('Source outputs have inconsistent row counts.', 'Ensure all source outputs describe the same records.'),
  'TOKENIZER_CONFIG_INVALID': ('Tokenizer configuration is invalid.', 'Check the tokenizer configuration and required padding token.'),
  'TOKENIZER_INPUT_INVALID': ('Tokenizer input is invalid.', 'Check tokenizer input types and UTF-8 encoding.'),
  'TOKENIZER_ENCODING_FAILED': ('The tokenizer could not encode its input.', 'Check tokenizer compatibility and input preparation.'),
  'TOKENIZER_INTERNAL_ERROR': ('The tokenizer failed internally.', 'Check local diagnostics and the installed agent build.'),
  'DATASET_TENSOR_INVALID': ('A dataset tensor is unsupported.', 'Use dense CPU tensors with resolved views.'),
  'DATASET_STORAGE_INVALID': ('Dataset tensor storage is invalid.', 'Check dataset tensor construction.'),
  'DATASET_MASK_INVALID': ('A dataset mask is invalid.', 'Use a boolean mask matching the dataset rows.'),
  'DATASET_INDEX_INVALID': ('A dataset row index is out of range.', 'Check dataset indexing and joins.'),
  'DATASET_MEMORY_LIMIT': ('Dataset preparation exceeded its memory budget.', 'Reduce the dataset slice or increase the agent total memory limit.'),
  'DATASET_SIZE_LIMIT': ('Dataset dimensions exceed supported sizes.', 'Reduce the dataset slice or field dimensions.'),
  'ALLOCATION_FAILED': ('A memory allocation failed.', 'Reduce the batch or dataset size and check available memory.'),
  'WORKER_OOM_KILLED': ('The worker exceeded its enforced memory limit.', 'Reduce task memory use or increase the agent total memory limit.'),
  'WORKER_EXIT_UNKNOWN': ('The worker stopped without a confirmed cause.', 'Inspect local process and operating system diagnostics.'),
  'WORKER_CONNECTION_LOST': ('Communication with the worker failed.', 'Inspect local worker diagnostics.'),
  'EXECUTION_DEADLINE_EXCEEDED': ('Worker execution exceeded its deadline.', 'Reduce task work or check the execution timeout.'),
}

STAGES = {
  'UNKNOWN': 'Unknown',
  'STARTING': 'Worker startup',
  'PLAN_LOADING': 'Plan loading',
  'DATASET_MATERIALIZATION': 'Dataset preparation',
  'MODEL_LOADING': 'Model loading',
  'STATE_LOADING': 'Input state loading',
  'DATASET_LOADING': 'Dataset loading',
  'SOURCE_PREPARATION': 'Source preparation',
  'FEDERATION': 'Federation',
  'TRAINING': 'Training',
  'EVALUATION': 'Evaluation',
  'OUTPUT_SERIALIZATION': 'Output serialization',
}


class AgentExecutionError(RuntimeError):
  def __init__(self, reason: str, stage: str):
    self.reason = reason if reason in REASONS else "UNKNOWN"
    self.stage = stage if stage in STAGES else "UNKNOWN"
    self.description, self.hint = REASONS[self.reason]
    super().__init__(f"{self.description} Last confirmed stage: {STAGES[self.stage]}. {self.hint}")


def diagnostic_counts(reports):
  counts = {}
  if not isinstance(reports, list):
    return ()
  for report in reports:
    if not isinstance(report, dict):
      continue
    count = report.get("count")
    if type(count) is not int or count <= 0:
      continue
    reason, stage = report.get("reason"), report.get("stage")
    reason = reason if isinstance(reason, str) and reason in REASONS else "UNKNOWN"
    stage = stage if isinstance(stage, str) and stage in STAGES else "UNKNOWN"
    key = (reason, stage)
    counts[key] = counts.get(key, 0) + count
  return tuple((f"{reason}: {REASONS[reason][0]} Last confirmed stage: {STAGES[stage]}. {REASONS[reason][1]}", count)
               for (reason, stage), count in sorted(counts.items()))
