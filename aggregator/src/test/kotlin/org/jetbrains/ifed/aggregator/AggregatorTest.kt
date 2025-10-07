package org.jetbrains.ifed.aggregator

import com.google.cloud.storage.BucketInfo
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.aggregator.api.*
import org.jetbrains.ifed.objectStorage.ObjectStorageType
import org.jetbrains.ifed.objectStorage.StorageContext
import org.jetbrains.ifed.pubsub.gcp.GcpReceiver
import org.jetbrains.ifed.pubsub.gcp.GcpSender
import org.jetbrains.ifed.pubsub.gcp.init.PubSubContext
import org.jetbrains.ifed.pubsub.gcp.init.SubscriptionFactory
import org.jetbrains.ifed.pubsub.gcp.init.TopicFactory
import org.jetbrains.objectStorage.api.objectGroupReference
import org.jetbrains.objectStorage.api.objectReference
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.io.File
import java.nio.file.Path
import java.nio.file.Paths


@Testcontainers
class AggregatorTest {
    companion object {
        const val PROJECT_ID = "test-project"
        const val REQUEST_TOPIC = "request-topic"
        const val REQUEST_SUB = "request-sub"
        const val STATUS_TOPIC = "status-topic"
        const val STATUS_SUB = "status-sub"

        val projectDir = requireNotNull(System.getProperty("projectDir"))
        val rootDir: File = File(projectDir).parentFile
    }

    @Container
    val pubsub = PubSubEmulator(60000)

    @Container
    val storage = StorageEmulator(PROJECT_ID, 60100)

    fun makeAggregationContext(storageContext: StorageContext) = AggregationContext(
        projectId = PROJECT_ID,
        requestSubId = REQUEST_SUB,
        statusTopicId = STATUS_TOPIC,
        userAgent = "AggregatorTest",
        port = 8080,
        pubsubEndpoint = pubsub.channel.endpoint,
        storage = storageContext,
    )

    @BeforeEach
    fun setUp() {
        val psCtx = PubSubContext(pubsub.channel, PROJECT_ID)
        TopicFactory(psCtx).use {
            it.create(STATUS_TOPIC)
            it.create(REQUEST_TOPIC)
        }

        SubscriptionFactory(psCtx).use {
            it.create(REQUEST_TOPIC, REQUEST_SUB)
            it.create(STATUS_TOPIC, STATUS_SUB)
        }
    }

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

    fun requestTopic() = GcpSender<AggregationRequest>(
        PROJECT_ID,
        REQUEST_TOPIC,
        "test-agent",
        pubsub.channel
    )

    fun statusTopic() = GcpReceiver(
        PROJECT_ID,
        STATUS_SUB,
        "test-agent",
        AggregationStatus.parser(),
        pubsub.channel,
        1
    )

    @TempDir
    lateinit var tempDir: Path

    // todo: perform real tf aggregation
    @Test
    fun testInplaceJsonMessages() = runTest {
        val aggCtx = makeAggregationContext(
            StorageContext(
                type = ObjectStorageType.INPLACE,
            )
        )

        val aggregation = launch { AggregationProcess(aggCtx).use { it.run() } }
        val requestTopic = requestTopic()
        val statusTopic = statusTopic()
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
        val aggCtx = makeAggregationContext(
            StorageContext(
                type = ObjectStorageType.FILE,
            )
        )

        val aggregation = launch { AggregationProcess(aggCtx).use { it.run() } }
        val requestTopic = requestTopic()
        val statusTopic = statusTopic()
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
        val aggCtx = makeAggregationContext(
            StorageContext(
                type = ObjectStorageType.FILE,
            )
        )

        val aggregation = launch { AggregationProcess(aggCtx).use { it.run() } }
        val requestTopic = requestTopic()
        val statusTopic = statusTopic()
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
    fun testGcs() {
        val bucket = storage.client.create(BucketInfo.of("my-new-bucket"))
        println("BUCKET: ${bucket.name}")

        /*println("GCS: ${gcs.emulatorEndpoint}")
        val options = StorageOptions.newBuilder()
            .setProjectId(gcs.projectId)
            .setHost("http://${gcs.emulatorEndpoint}")
            .setRetrySettings(ServiceOptions.getNoRetrySettings())
            .setCredentials(NoCredentials.getInstance())
            .build()

        options.service.use { storage ->
            val bucket = storage.create(BucketInfo.of("my-new-bucket"))
            println("BUCKET: ${bucket.name}")
        }*/


        // The name for the new bucket
        //val bucketName: String? = args[0] // "my-new-bucket";


        // Creates the new bucket
        //val bucket: Bucket? = storage.create(BucketInfo.of(bucketName))

        /*StorageSettings.newBuilder().setEndpoint(gcs.emulatorEndpoint).build()

        val options: DatastoreOptions = DatastoreOptions
            .newBuilder()
            .setHost(gcs.emulatorEndpoint)
            .setCredentials(NoCredentials.getInstance())
            .setRetrySettings(ServiceOptions.getNoRetrySettings())
            .setProjectId(gcs.projectId)
            .build()
        val datastore: Datastore = options.getService()
        */
        /*val key: Key? = datastore.newKeyFactory().setKind("Task").newKey("sample")
        val entity: Entity? = Entity.newBuilder(key).set("description", "my description").build()
        datastore.put(entity)
        assertThat(datastore.get(key).getString("description")).isEqualTo("my description")
        }*/

        //val endpoint = gcs.emulatorEndpoint
        //throw Exception("GCS: $endpoint")
    }
}