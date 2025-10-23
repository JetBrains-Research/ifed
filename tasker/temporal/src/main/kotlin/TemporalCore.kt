package org.jetbrains.ifed.tasker.temporal

import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.serviceclient.WorkflowServiceStubs
import io.temporal.serviceclient.WorkflowServiceStubsOptions
import io.temporal.worker.WorkerFactory
import org.jetbrains.ifed.tasker.api.proto.Task
import org.jetbrains.ifed.tasker.api.service.ComputationCore
import org.jetbrains.ifed.tasker.api.service.ComputationTask

data class TemporalContext(
    val serverEndpoint: String,
    val taskQueue: String,
)

class TemporalTask(
    private val workflow: ComputationWorkflow,
    override val taskId: String
) : ComputationTask {
    override fun status() = workflow.status()

    override fun cancel() {
        TODO("Not yet implemented")
    }
}

// todo: split by roles: worker / starter
class TemporalCore(private val context: TemporalContext) : ComputationCore, AutoCloseable {
    companion object {
        private val log = org.slf4j.LoggerFactory.getLogger(TemporalCore::class.java)
    }

    private val factory = createWorkerFactory()
    private val client = createWorkflowClient()

    init {
        log.info("Starting Temporal worker...")
        val worker = factory.newWorker(context.taskQueue)
        worker.registerWorkflowImplementationTypes(ComputationWorkflowImpl::class.java)
        worker.registerActivitiesImplementations(ComputationActivityImpl())
        factory.start()
    }

    override fun createTask(spec: Task): String {
        val workflow = client.newWorkflowStub(
            ComputationWorkflow::class.java,
            WorkflowOptions.newBuilder()
                .setTaskQueue(context.taskQueue)
                .build()
        )

        // todo: set a timeout for execution
        val started = WorkflowClient.start { workflow.execute(spec) }
        log.info("Starting workflow for computation task: ${started.workflowId}")
        return started.workflowId
    }

    override fun findTask(taskId: String): ComputationTask? {
        try {
            val workflow = client.newWorkflowStub(
                ComputationWorkflow::class.java,
                taskId
            )

            return TemporalTask(workflow, taskId)
        } catch (_: IllegalArgumentException) {
            log.info("No workflow found for task id: $taskId")
            return null
        }
    }

    override fun close() {
        log.info("Stopping Temporal worker...")
        factory.shutdown()
        factory.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun createWorkerFactory(): WorkerFactory {
        val service = WorkflowServiceStubs.newServiceStubs(
            WorkflowServiceStubsOptions.newBuilder()
                .setTarget(context.serverEndpoint)
                .build()
        )

        val client = WorkflowClient.newInstance(service)
        return WorkerFactory.newInstance(client)
    }

    private fun createWorkflowClient(): WorkflowClient {
        // todo: support TLS
        val service = WorkflowServiceStubs.newServiceStubs(
            WorkflowServiceStubsOptions.newBuilder()
                .setTarget(context.serverEndpoint)
                .build()
        )

        return WorkflowClient.newInstance(service)
    }
}