package org.jetbrains.ifed.aggregator.service

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.temporal.activity.ActivityOptions
import io.temporal.client.WorkflowOptions
import io.temporal.worker.WorkerFactory
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.aggregator.api.AggregationActivity
import org.jetbrains.ifed.aggregator.api.AggregationResult
import org.jetbrains.ifed.aggregator.api.AggregationTask
import org.jetbrains.ifed.aggregator.api.Constants
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageRoot
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.engine.api.ComputationEngineType
import org.jetbrains.ifed.temporal.server.TemporalServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path
import java.time.Duration

@WorkflowInterface
interface RunActivity {
    @WorkflowMethod
    fun run(task: AggregationTask): AggregationResult
}

class RunActivityImpl : RunActivity {
    private val activity = Workflow.newActivityStub(
        AggregationActivity::class.java,
        ActivityOptions.newBuilder()
            .setTaskQueue(Constants.AGGREGATION_TASK_QUEUE)
            .setStartToCloseTimeout(Duration.ofMinutes(1))
            .build()
    )

    override fun run(task: AggregationTask) = activity.aggregate(task)
}

@Testcontainers
class AggregatorTest {
    val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))

    @Container
    val temporal: TemporalServer = TemporalServer(rootDir)

    @Test
    fun testHealthCheck() = runTest {
        val ctx = AggregatorContext(temporalEndpoint = temporal.endpoint)
        AggregatorService(ctx).use { server ->
            server.start()
            val port = server.port()
            HttpClient(CIO).use { client ->
                val response = client.get("http://localhost:$port/")
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("Ok", response.bodyAsText())
            }
        }
    }

    @Test
    fun testAggregation() {
        val workers = WorkerFactory.newInstance(temporal.client)
        val worker = workers.newWorker("workflow-queue")
        worker.registerWorkflowImplementationTypes(RunActivityImpl::class.java)
        val workflow = temporal.client.newWorkflowStub(
            RunActivity::class.java,
            WorkflowOptions.newBuilder().setTaskQueue("workflow-queue").build()
        )

        val task = AggregationTask(
            plan = ArtifactReference.inplaceText("""{"agg": "sum"}"""),
            sourceCheckpoints = ArtifactGroupReference(
                dir = "/sources",
                refs = listOf(
                    ArtifactReference.inplaceText("1"),
                    ArtifactReference.inplaceText("2"),
                    ArtifactReference.inplaceText("3"),
                )
            ),
            targetCheckpoint = ArtifactReference(
                "/target",
            ),
            engine = ComputationEngine(
                type = ComputationEngineType.JSON,
                version = "1.0",
            ),
            storage = ArtifactStorageRoot.InPlace
        )

        workers.start()
        AggregatorService(AggregatorContext(temporalEndpoint = temporal.endpoint)).use { server ->
            server.start()
            val result = workflow.run(task)
            assertEquals("6", result.targetCheckpoint.inplaceContent)
        }

        workers.shutdownNow()
        workers.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)
    }
}
