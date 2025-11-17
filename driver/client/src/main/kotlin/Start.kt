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
import kotlinx.coroutines.delay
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
  val initCheckpointPath by option(
    ArgType.String,
    fullName = "init",
    description = "Path to the init checkpoint file"
  ).required()

  val gcsEndpoint by option(
    ArgType.String,
    fullName = "gcs",
    description = "Google Cloud Storage endpoint"
  )

  val bucket by option(ArgType.String, fullName = "bucket", description = "GCS bucket name").default("test-bucket")
  val project by option(ArgType.String, fullName = "project", description = "GCP project ID").default("test-project")
  val driverEndpoint by option(
    ArgType.String,
    fullName = "driver",
    description = "Driver service endpoint"
  )

  val wait by option(ArgType.Boolean, fullName = "wait", description = "Wait for the task to finish").default(true)
  val dev by option(ArgType.Boolean, fullName = "dev", description = "Run in development mode").default(false)
  val docker by option(ArgType.Boolean, fullName = "docker", description = "Run in docker mode").default(false)
  val result by option(
    ArgType.String,
    fullName = "result",
    description = "Path to the result file"
  )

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
    val checkpoint = ByteString(File(initCheckpointPath).readBytes())
    val gcs =
      if (dev || docker) "http://localhost:50003"
      else requireNotNull(gcsEndpoint) { "GCS endpoint is required" }

    val driver =
      if (dev) "http://localhost:55004"
      else if (docker) "http://localhost:50004"
      else requireNotNull(driverEndpoint) { "Driver endpoint is required" }


    val gcsSpec = ArtifactStorageSpec.Gcs(
      projectId = project,
      endpoint = gcs,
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
      var status = postTask(driver, task)
      log.info("Task status: {}", status)

      if (!wait) {
        return@runBlocking
      }

      status = getTaskStatus(driver, status.taskId)
      while (!status.isFinished()) {
        delay(1000)
        status = getTaskStatus(driver, status.taskId)
      }

      if (status.error != null) {
        log.error("Task failed: {}", status.error)
      } else {
        log.info("Task completed successfully: {}", status.result)
      }

      if (result != null) {
        val content = storage.read(status.result!!.targetCheckpoint)
        File(result!!).writeBytes(content.toByteArray())
        log.info("Result written to {}", result)
      }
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

  private suspend fun postTask(endpoint: String, task: FederatedTask): FederatedTaskStatus {
    val response = client.post("$endpoint/driver/v1/tasks") {
      contentType(ContentType.Application.Json)
      setBody(task)
    }

    return response.body<FederatedTaskStatus>()
  }

  private suspend fun getTaskStatus(endpoint: String, taskId: String): FederatedTaskStatus {
    val response = client.get("$endpoint/driver/v1/tasks/$taskId")
    return response.body<FederatedTaskStatus>()
  }
}
