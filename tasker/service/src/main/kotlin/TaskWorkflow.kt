package org.jetbrains.ifed.tasker.service

/*import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityMethod
import io.temporal.activity.ActivityOptions
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import java.time.Duration

// Data classes for the workflow
data class TaskRequest(
    val taskId: String,
    val taskName: String,
    val assignee: String,
    val priority: Int
)

data class TaskResult(
    val taskId: String,
    val status: String,
    val completedBy: String,
    val processingTime: Long
)

// Activity interface - defines business logic operations
@ActivityInterface
interface TaskActivities {
    @ActivityMethod
    fun validateTask(request: TaskRequest): Boolean

    @ActivityMethod
    fun assignTask(request: TaskRequest): String

    @ActivityMethod
    fun processTask(taskId: String): Boolean

    @ActivityMethod
    fun notifyCompletion(taskId: String, assignee: String): Unit
}

// Workflow interface - defines the orchestration
@WorkflowInterface
interface TaskWorkflow {
    @WorkflowMethod
    fun executeTask(request: TaskRequest): TaskResult
}

// Workflow implementation
class TaskWorkflowImpl : TaskWorkflow {

    // Create activity stub with timeout configurations
    private val activities: TaskActivities = Workflow.newActivityStub(
        TaskActivities::class.java,
        ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofMinutes(5))
            .setRetryOptions(
                io.temporal.common.RetryOptions.newBuilder()
                    .setMaximumAttempts(3)
                    .build()
            )
            .build()
    )

    override fun executeTask(request: TaskRequest): TaskResult {
        val startTime = System.currentTimeMillis()

        // Step 1: Validate the task
        val isValid = activities.validateTask(request)
        if (!isValid) {
            return TaskResult(
                taskId = request.taskId,
                status = "FAILED_VALIDATION",
                completedBy = "",
                processingTime = System.currentTimeMillis() - startTime
            )
        }

        // Step 2: Assign the task
        val assignedTo = activities.assignTask(request)

        // Step 3: Process the task
        val processed = activities.processTask(request.taskId)

        val status = if (processed) "COMPLETED" else "FAILED"

        // Step 4: Send notification if successful
        if (processed) {
            activities.notifyCompletion(request.taskId, assignedTo)
        }

        return TaskResult(
            taskId = request.taskId,
            status = status,
            completedBy = assignedTo,
            processingTime = System.currentTimeMillis() - startTime
        )
    }
}

object TemporalWorker {
    private val logger = LoggerFactory.getLogger(TemporalWorker::class.java)
    const val TASK_QUEUE = "task-workflow-queue"

    fun startWorker() {
        // Create connection to Temporal server
        val service = WorkflowServiceStubs.newLocalServiceStubs()
        val client = WorkflowClient.newInstance(service)

        // Create worker factory
        val factory = WorkerFactory.newInstance(client)

        // Create worker that listens on the task queue
        val worker = factory.newWorker(TASK_QUEUE)

        // Register workflow implementation
        worker.registerWorkflowImplementationTypes(TaskWorkflowImpl::class.java)

        // Register activities implementation
        worker.registerActivitiesImplementations(TaskActivitiesImpl())

        logger.info("Starting Temporal worker...")
        factory.start()
        logger.info("Temporal worker started and listening on queue: $TASK_QUEUE")
    }
}

// Client to start workflows
object TemporalClient {
    private val logger = LoggerFactory.getLogger(TemporalClient::class.java)

    fun executeTaskWorkflow(request: TaskRequest): TaskResult {
        val service = WorkflowServiceStubs.newLocalServiceStubs()
        val client = WorkflowClient.newInstance(service)

        // Create workflow stub
        val workflow = client.newWorkflowStub(
            TaskWorkflow::class.java,
            io.temporal.client.WorkflowOptions.newBuilder()
                .setTaskQueue(TemporalWorker.TASK_QUEUE)
                .setWorkflowId("task-workflow-${request.taskId}")
                .build()
        )

        logger.info("Starting workflow for task: ${request.taskId}")

        // Execute workflow synchronously
        val result = workflow.executeTask(request)

        logger.info("Workflow completed with status: ${result.status}")
        return result
    }
}*/