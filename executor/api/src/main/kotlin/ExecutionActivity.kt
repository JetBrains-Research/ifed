package org.jetbrains.ifed.executor.api

import io.temporal.activity.ActivityInterface

@ActivityInterface
interface ExecutionActivity {
  fun init(args: InitArgs): InitResult
  fun aggregate(args: AggregationArgs): AggregationResult
  fun extractAgentPlan(args: AgentPlanArgs): AgentPlanResult
  fun prepare(args: PreparationArgs): PreparationResult
  fun finalize(args: FinalizationArgs): FinalizationResult
}
