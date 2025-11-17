package org.jetbrains.ifed.aggregator.api

import io.temporal.activity.ActivityInterface

@ActivityInterface
interface ExecutionActivity {
  fun aggregate(args: AggregationArgs): AggregationResult
  fun createClientPlan(args: ClientPlanArgs): ClientPlanResult
}
