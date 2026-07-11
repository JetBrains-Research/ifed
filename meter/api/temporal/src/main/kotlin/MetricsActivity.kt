package org.jetbrains.ifed.meter.api.temporal

import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityMethod

@ActivityInterface
interface MetricsActivity {
  @ActivityMethod
  fun push(args: MetricsArgs)

  @ActivityMethod
  fun finish(args: FinishArgs)
}
