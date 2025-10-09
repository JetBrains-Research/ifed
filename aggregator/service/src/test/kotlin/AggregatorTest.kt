package org.jetbrains.ifed.aggregator.service

//import com.google.protobuf.ByteString
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.aggregator.api.proto.AggregationRequest
import org.jetbrains.ifed.aggregator.api.proto.AggregationStatus
import org.jetbrains.ifed.aggregator.api.proto.aggregationRequest
import org.jetbrains.ifed.aggregator.engine.api.proto.AggregationEngine
import org.jetbrains.ifed.aggregator.engine.api.proto.aggregationEngine
import org.jetbrains.ifed.objectStorage.api.proto.objectGroupReference
import org.jetbrains.ifed.objectStorage.api.proto.objectReference
import org.jetbrains.ifed.objectStorage.factory.ObjectStorageType
import org.jetbrains.ifed.objectStorage.factory.StorageContext
import org.jetbrains.ifed.pubsub.gcp.server.StorageEmulator
import org.jetbrains.pubsub.gcp.server.PubSubEmulator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path
import java.nio.file.Paths


@Testcontainers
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
    val pubsub = PubSubEmulator(60000, rootDir, PROJECT_ID)

    //@Container
    //val storage = StorageEmulator(60100, PROJECT_ID)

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
            userAgent = "AggregatorTest",
            port = 8080,
            pubsubEndpoint = pubsub.endpoint,
            storage = StorageContext(
                type = ObjectStorageType.INPLACE,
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
            userAgent = "AggregatorTest",
            port = 8080,
            pubsubEndpoint = pubsub.endpoint,
            storage = StorageContext(
                type = ObjectStorageType.FILE,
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
            userAgent = "AggregatorTest",
            port = 8080,
            pubsubEndpoint = pubsub.endpoint,
            storage = StorageContext(
                type = ObjectStorageType.FILE,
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
        StorageEmulator(60100, PROJECT_ID, rootDir).use { storage ->
            storage.start()
            val bucket = storage.createBucket(BUCKET_NAME, BUCKET_PREFIX)

            val ctx = AggregationContext(
                projectId = PROJECT_ID,
                requestTopicId = REQUEST_TOPIC,
                statusTopicId = STATUS_TOPIC,
                userAgent = "AggregatorTest",
                port = 8080,
                pubsubEndpoint = pubsub.endpoint,
                storage = StorageContext(
                    type = ObjectStorageType.GCP,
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
}