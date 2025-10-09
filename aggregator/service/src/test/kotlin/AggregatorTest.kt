package org.jetbrains.ifed.aggregator.service

import com.google.protobuf.ByteString
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.aggregator.api.proto.*
import org.jetbrains.ifed.objectStorage.api.proto.objectGroupReference
import org.jetbrains.ifed.objectStorage.api.proto.objectReference
import org.jetbrains.ifed.objectStorage.factory.ObjectStorageType
import org.jetbrains.ifed.objectStorage.factory.StorageContext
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

        val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))
    }

    @Container
    val pubsub = PubSubEmulator(60000, rootDir, PROJECT_ID)

    //@Container
    //val storage = StorageEmulator(60100, PROJECT_ID)

    fun inplaceRequest(id: String, plan: String, checkpoints: List<String>) = aggregationRequest {
        requestId = id
        this.plan = objectReference {
            content = ByteString.copyFrom(plan.encodeToByteArray())
        }
        this.checkpoints = objectGroupReference {
            ref += checkpoints.map {
                objectReference {
                    content = ByteString.copyFrom(it.encodeToByteArray())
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
    fun testGcs() {
        //val bucket = storage.client.create(BucketInfo.of("my-new-bucket"))
        //println("BUCKET: ${bucket.name}")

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