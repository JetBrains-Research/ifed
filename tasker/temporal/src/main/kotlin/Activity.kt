package org.jetbrains.ifed.tasker.temporal

import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityMethod

@ActivityInterface
interface ComputationActivity {
    @ActivityMethod
    fun aggregate() // client checkpoints
}