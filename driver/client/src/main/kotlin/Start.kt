package org.jetbrains.ifed.driver.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import kotlinx.cli.*
import kotlinx.coroutines.runBlocking
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.common.server.durationModule
import org.jetbrains.ifed.driver.api.FederatedTask
import org.jetbrains.ifed.driver.api.FederatedTaskStatus
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import java.util.*
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(ExperimentalCli::class)
class Start : Subcommand("start", "Start federated compute task") {
  val taskPath by argument(ArgType.String, fullName = "task-path")

  val planPath by option(ArgType.String, fullName = "plan", description = "Path to the plan file").required()
  val checkpointPath by option(
    ArgType.String,
    fullName = "checkpoint",
    description = "Path to the checkpoint file"
  ).required()

  val gcsEndpoint by option(
    ArgType.String,
    fullName = "gcs",
    description = "Google Cloud Storage endpoint"
  ).default("http://localhost:50003")
  val bucket by option(ArgType.String, fullName = "bucket", description = "GCS bucket name").default("test-bucket")
  val project by option(ArgType.String, fullName = "project", description = "GCP project ID").default("test-project")
  val driverEndpoint by option(
    ArgType.String,
    fullName = "driver",
    description = "Driver service endpoint"
  ).default("http://localhost:55004")

  val log: Logger = LoggerFactory.getLogger(Start::class.java)

  val client = HttpClient(CIO) {
    install(ContentNegotiation) {
      jackson {
        registerKotlinModule()
        registerModule(durationModule)
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
      }
    }
  }

  val parser: ObjectMapper = ObjectMapper()
    .registerKotlinModule()
    .registerModule(durationModule)
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)

  @OptIn(ExperimentalAtomicApi::class)
  override fun execute() {
    val plan = ByteString(File(planPath).readBytes())
    val checkpoint = ByteString(File(checkpointPath).readBytes())
    // @note we cannot use task.storage because it addresses artifact storage by internal docker endpoint,
    // that is not accessible from outside the docker network, on the other hand, we cannot use external address
    // because agent hive cannot connect to it
    val gcsSpec = ArtifactStorageSpec.Gcs(
      projectId = project,
      endpoint = gcsEndpoint,
      bucketName = bucket,
      prefix = UUID.randomUUID().toString(),
    )

    val storage = createArtifactStorage(gcsSpec)
    runBlocking {
      val planPath = storage.write("source/plan.pb", plan)
      log.info("Plan written to ${storage.readAccess(planPath).target}")
      val checkpointPath = storage.write("source/init.ckpt", checkpoint)
      (log.info("Checkpoint written to ${storage.readAccess(checkpointPath).target}"))

      val task = parseTask(planPath, checkpointPath, gcsSpec)
      log.info("Starting federated compute task: {}", task)
      val status = postTask(task)
      log.info("Task status: {}", status)
    }
  }

  private fun parseTask(
    plan: ArtifactReference,
    checkpoint: ArtifactReference,
    storage: ArtifactStorageSpec.Gcs
  ): FederatedTask {
    val template = parser.readValue<FederatedTask>(File(taskPath))
    return template.copy(
      storage = storage,
      computation = template.computation.copy(
        plan = plan,
        sourceCheckpoint = checkpoint
      )
    )
  }

  private suspend fun postTask(task: FederatedTask): FederatedTaskStatus {
    val response = client.post("$driverEndpoint/driver/v1/tasks") {
      contentType(ContentType.Application.Json)
      setBody(task)
    }

    return response.body<FederatedTaskStatus>()
  }
}
