package org.jetbrains.ifed.executor.api

import io.temporal.activity.ActivityInterface

@ActivityInterface
interface ExecutionActivity {
  fun init(args: InitArgs): InitResult
  fun aggregate(args: AggregationArgs): AggregationResult
  fun prepare(args: PreparationArgs): PreparationResult
  fun finalize(args: FinalizationArgs): FinalizationResult
}
