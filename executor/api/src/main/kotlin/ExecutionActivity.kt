package org.jetbrains.ifed.executor.api

import io.temporal.activity.ActivityInterface

@ActivityInterface
interface ExecutionActivity {
  fun aggregate(args: AggregationArgs): AggregationResult
  fun createClientPlan(args: ClientPlanArgs): ClientPlanResult
}
