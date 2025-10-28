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
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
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
        AggregatorStarter(ctx).use { server ->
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
            storage = ArtifactStorageSpec.InPlace
        )
        
        workers.start()
        AggregatorStarter(AggregatorContext(temporalEndpoint = temporal.endpoint)).use { server ->
            server.start()
            val result = workflow.run(task)
            assertEquals("6", result.targetCheckpoint.inplaceContent)
        }

        workers.shutdownNow()
        workers.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)
    }
}


/*@Testcontainers
class AggregatorTest {
    companion object {
        const val PROJECT_ID = "test-project"
        const val REQUEST_TOPIC = "request-topic"
        const val STATUS_TOPIC = "status-topic"
        const val BUCKET_NAME = "test-bucket"
        const val BUCKET_PREFIX = "test/prefix"

        val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))
    }

    @Container
    val pubsub = PubSubEmulator(rootDir, PROJECT_ID)

    fun inplaceRequest(id: String, plan: String, checkpoints: List<String>) = aggregationRequest {
        requestId = id
        this.plan = objectReference {
            content = com.google.protobuf.ByteString.copyFrom(plan.encodeToByteArray())
        }
        this.checkpoints = objectGroupReference {
            ref += checkpoints.map {
                objectReference {
                    content = com.google.protobuf.ByteString.copyFrom(it.encodeToByteArray())
                }
            }
        }
        engine = aggregationEngine {
            type = AggregationEngine.Type.JSON
        }
    }

    fun fileRequest(id: String, plan: Path, checkpoints: List<Path>, result: Path, engine: AggregationEngine.Type) =
        aggregationRequest {
            requestId = id
            this.plan = objectReference {
                path = plan.toString()
            }
            this.checkpoints = objectGroupReference {
                ref += checkpoints.map {
                    objectReference {
                        path = it.toString()
                    }
                }
            }
            resultPath = result.toString()
            this.engine = aggregationEngine {
                type = engine
            }
        }

    fun resource(path: String): Path =
        Paths.get(requireNotNull(javaClass.classLoader.getResource(path)) {
            "Resource not found: $path"
        }.toURI())

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun testInplaceJsonMessages() = runTest {
        val ctx = AggregationContext(
            projectId = PROJECT_ID,
            requestTopicId = REQUEST_TOPIC,
            statusTopicId = STATUS_TOPIC,
            pubsubEndpoint = pubsub.endpoint,
            storage = ArtifactStorageContext(
                type = ArtifactStorageType.INPLACE,
            ),
        )

        val aggregation = launch { AggregationProcess(ctx).use { it.run() } }
        val requestTopic = pubsub.topicIn<AggregationRequest>(REQUEST_TOPIC)
        val statusTopic = pubsub.topicOut(STATUS_TOPIC, AggregationStatus.parser())
        try {
            requestTopic.send(inplaceRequest("1", """{"agg": "sum"}""", listOf("1", "2", "3")))
            val statuses = statusTopic.flow().map { it.ack(); it.msg }.take(1).toList()
            assert(statuses.size == 1)
            val status = statuses.first()
            assert(status.requestId == "1")
            assert(status.success.checkpoint.content.toStringUtf8() == "6")
        } finally {
            requestTopic.close()
            statusTopic.close()
            aggregation.cancelAndJoin()
        }
    }

    @Test
    fun testFileJsonMessages() = runTest {
        val ctx = AggregationContext(
            projectId = PROJECT_ID,
            requestTopicId = REQUEST_TOPIC,
            statusTopicId = STATUS_TOPIC,
            pubsubEndpoint = pubsub.endpoint,
            storage = ArtifactStorageContext(
                type = ArtifactStorageType.FILE,
            ),
        )

        val aggregation = launch { AggregationProcess(ctx).use { it.run() } }
        val requestTopic = pubsub.topicIn<AggregationRequest>(REQUEST_TOPIC)
        val statusTopic = pubsub.topicOut(STATUS_TOPIC, AggregationStatus.parser())
        val resultPath = tempDir.resolve("result.json")
        try {
            requestTopic.send(
                fileRequest(
                    "1",
                    resource("testFileJsonMessages/input/plan.json"),
                    listOf("1", "2", "3").map {
                        resource("testFileJsonMessages/input/checkpoint$it.json")
                    },
                    result = resultPath,
                    engine = AggregationEngine.Type.JSON
                )
            )
            val statuses = statusTopic.flow().map { it.ack(); it.msg }.take(1).toList()
            assert(statuses.size == 1)
            val status = statuses.first()
            assert(status.requestId == "1")
            assert(status.success.checkpoint.path == resultPath.toString())
            val expectedResult = resource("testFileJsonMessages/expected/result.json").toFile().readText()
            val actualResult = resultPath.toFile().readText()
            assert(expectedResult == actualResult)
        } finally {
            requestTopic.close()
            statusTopic.close()
            aggregation.cancelAndJoin()
        }
    }

    @Test
    fun testFileTffMessages() = runTest {
        val ctx = AggregationContext(
            projectId = PROJECT_ID,
            requestTopicId = REQUEST_TOPIC,
            statusTopicId = STATUS_TOPIC,
            pubsubEndpoint = pubsub.endpoint,
            storage = ArtifactStorageContext(
                type = ArtifactStorageType.FILE,
            ),
        )

        val aggregation = launch { AggregationProcess(ctx).use { it.run() } }
        val requestTopic = pubsub.topicIn<AggregationRequest>(REQUEST_TOPIC)
        val statusTopic = pubsub.topicOut(STATUS_TOPIC, AggregationStatus.parser())
        val resultPath = tempDir.resolve("result.bin")
        try {
            requestTopic.send(
                fileRequest(
                    "1",
                    resource("testFileTffMessages/input/plan.bin"),
                    listOf("1", "2", "3").map {
                        resource("testFileTffMessages/input/checkpoint$it.bin")
                    },
                    result = resultPath,
                    engine = AggregationEngine.Type.TFF
                )
            )
            val statuses = statusTopic.flow().map { it.ack(); it.msg }.take(1).toList()
            assert(statuses.size == 1)
            val status = statuses.first()
            assert(status.requestId == "1")
            assert(status.success.checkpoint.path == resultPath.toString())
            val expectedResult = resource("testFileTffMessages/expected/result.bin").toFile().readText()
            val actualResult = resultPath.toFile().readText()
            assert(expectedResult == actualResult)
        } finally {
            requestTopic.close()
            statusTopic.close()
            aggregation.cancelAndJoin()
        }
    }

    @Test
    fun testGcs() = runTest {
        StorageEmulator(PROJECT_ID, rootDir).use { storage ->
            storage.start()
            val bucket = storage.createBucket(BUCKET_NAME, BUCKET_PREFIX)

            val ctx = AggregationContext(
                projectId = PROJECT_ID,
                requestTopicId = REQUEST_TOPIC,
                statusTopicId = STATUS_TOPIC,
                pubsubEndpoint = pubsub.endpoint,
                storage = ArtifactStorageContext(
                    type = ArtifactStorageType.GCS,
                    bucketName = BUCKET_NAME,
                    prefix = BUCKET_PREFIX,
                    endpoint = storage.endpoint,
                    projectId = PROJECT_ID,
                ),
            )

            val aggregation = launch { AggregationProcess(ctx).use { it.run() } }
            val requestTopic = pubsub.topicIn<AggregationRequest>(REQUEST_TOPIC)
            val statusTopic = pubsub.topicOut(STATUS_TOPIC, AggregationStatus.parser())
            val planPath = Path.of("input/plan.bin")
            val checkpointPaths = listOf("1", "2", "3").map { Path.of("input/checkpoint$it.bin") }
            val resultPath = Path.of("output/result.bin")
            val resourceBasePath = Path.of("testFileTffMessages")
            bucket.write(
                planPath.toString(),
                ByteString(
                    resource(
                        resourceBasePath.resolve(planPath).toString()
                    ).toFile().readBytes()
                )
            )

            checkpointPaths.forEach {
                val resourcePath = resourceBasePath.resolve(it)
                bucket.write(
                    it.toString(),
                    ByteString(resource(resourcePath.toString()).toFile().readBytes())
                )
            }

            try {
                requestTopic.send(
                    fileRequest(
                        "1",
                        Path.of("input/plan.bin"),
                        listOf("1", "2", "3").map { Path.of("input/checkpoint$it.bin") },
                        result = resultPath,
                        engine = AggregationEngine.Type.TFF
                    )
                )
                val statuses = statusTopic.flow().map { it.ack(); it.msg }.take(1).toList()
                assert(statuses.size == 1)
                val status = statuses.first()
                assert(status.requestId == "1")
                assert(status.success.checkpoint.path == resultPath.toString())

                val expectedResult =
                    ByteString(resource("testFileTffMessages/expected/result.bin").toFile().readBytes())
                val actualResult = bucket.read(objectReference { path = resultPath.toString() })
                assert(expectedResult == actualResult)
            } finally {
                requestTopic.close()
                statusTopic.close()
                aggregation.cancelAndJoin()
            }
        }
    }
}*/