package org.jetbrains.ifed.driver.client

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonDeserializer
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.cli.*
import kotlinx.coroutines.runBlocking
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageType
import org.jetbrains.ifed.artifactStorage.factory.checksum
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.driver.api.FederatedTask
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import java.util.*
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

// task start /path/to/task.json --plan /path/to/plan.json --checkpoint /path/to/checkpoint.json --gcs localhost:8080
@OptIn(ExperimentalCli::class)
class Start : Subcommand("start", "Start federated compute task") {
  val taskPath by argument(ArgType.String, fullName = "task-path")

  val planPath by option(ArgType.String, fullName = "plan", description = "Path to the plan file").required()
  val checkpointPath by option(
    ArgType.String,
    fullName = "checkpoint",
    description = "Path to the checkpoint file"
  ).required()

  val gcs by option(ArgType.String, fullName = "gcs", description = "Google Cloud Storage URI").required()
  val bucket by option(ArgType.String, fullName = "bucket", description = "GCS bucket name").default("test-bucket")
  val project by option(ArgType.String, fullName = "project", description = "GCP project ID").default("test-project")

  val log: Logger = LoggerFactory.getLogger(Start::class.java)
  val durationModule = SimpleModule().apply {
    addDeserializer(Duration::class.java, object : JsonDeserializer<Duration>() {
      override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Duration {
        return Duration.parse(p.text)
      }
    })
  }

  val parser: ObjectMapper = ObjectMapper()
    .registerKotlinModule()
    .registerModule(durationModule)
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)

  @OptIn(ExperimentalAtomicApi::class)
  override fun execute() {
    val plan = ByteString(File(planPath).readBytes())
    val checkpoint = ByteString(File(checkpointPath).readBytes())
    val task = parseTask(plan, checkpoint)
    log.info("Starting federated compute task: {}", task)
    val storage = createArtifactStorage(task.storage)
    runBlocking {
      val planPath = storage.write(task.computation.plan.path, plan).path
      log.info("Plan written to $planPath")
      val checkpointPath = storage.write(task.computation.sourceCheckpoint.path, checkpoint).path
      (log.info("Checkpoint written to $checkpointPath"))
    }
  }

  private fun parseTask(plan: ByteString, checkpoint: ByteString): FederatedTask {
    val template = parser.readValue<FederatedTask>(File(taskPath))
    val prefix = UUID.randomUUID().toString()
    return template.copy(
      storage = ArtifactStorageType.Gcs(
        projectId = project,
        emulatorEndpoint = gcs,
        bucketName = bucket,
        prefix = prefix,
      ),
      computation = template.computation.copy(
        plan = ArtifactReference(
          path = planPath,
          checksum = plan.checksum()
        ),
        sourceCheckpoint = ArtifactReference(
          path = checkpointPath,
          checksum = checkpoint.checksum()
        )
      )
    )
  }
}
