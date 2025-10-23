package org.jetbrains.ifed.tasker.temporal

import io.temporal.activity.ActivityOptions
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.tasker.api.proto.Task
import org.jetbrains.ifed.tasker.api.proto.TaskPhase
import org.jetbrains.ifed.tasker.api.proto.TaskStatus
import org.jetbrains.ifed.tasker.api.proto.taskStatus
import java.time.Duration

// todo: handle cancels -- remove artifacts
// todo: state -- to activities
class ComputationWorkflowImpl : ComputationWorkflow {
    companion object {
        private val log = Workflow.getLogger(ComputationWorkflowImpl::class.java)
    }

    private var status: TaskStatus = taskStatus {
        phase = TaskPhase.INIT
    }

    private val activity = Workflow.newActivityStub(
        ComputationActivity::class.java,
        ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofMinutes(5))
            .setRetryOptions(
                io.temporal.common.RetryOptions.newBuilder()
                    .setMaximumAttempts(3)
                    .build()
            ).build()
    )

    // todo: how to make checkpoints on temporal server?
    // todo: subscribe to pubsub for aggregating status
    override fun execute(task: Task): TaskStatus {
        status = taskStatus {
            phase = TaskPhase.SUBMITTED
        }

        //Async.function {  }
        activity.aggregate()
        Workflow.sleep(1000)
        status = taskStatus {
            phase = TaskPhase.DONE
        }

        return status
    }

    override fun status() = status
}