package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.default
import kotlinx.cli.required
import kotlinx.coroutines.runBlocking
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.driver.api.FederatedTask
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import java.util.*
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(ExperimentalCli::class)
class Start : BaseCommand("start", "Start federated compute task") {
  companion object {
    val log: Logger = LoggerFactory.getLogger(Start::class.java)
  }

  val taskPath by argument(ArgType.String, fullName = "task-path")
  val planPath by option(ArgType.String, fullName = "plan", description = "Path to the plan file").required()
  val initPath by option(
    ArgType.String,
    fullName = "init",
    description = "Path to the init checkpoint file"
  ).required()

  val wait by option(ArgType.Boolean, fullName = "wait", description = "Wait for the task to finish").default(true)
  val dumpPath by option(
    ArgType.String,
    fullName = "dump",
    description = "Path to the result file"
  )

  val parser: ObjectMapper = ObjectMapper()
    .registerKotlinModule()
    .registerModule(durationModule)
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)

  @OptIn(ExperimentalAtomicApi::class)
  override fun execute() {
    val plan = ByteString(File(planPath).readBytes())
    val checkpoint = ByteString(File(initPath).readBytes())
    runBlocking {
      val prefix = UUID.randomUUID().toString()
      val serverPlanPath = storage.write("$prefix/source/plan.pb", plan)
      log.info("Plan written to ${storage.readAccess(serverPlanPath).target}")
      val initPath = storage.write("$prefix/source/init.ckpt", checkpoint)
      (log.info("Checkpoint written to ${storage.readAccess(initPath).target}"))
      // todo: support plan upload after extracting iteration number from it
      val agentPlanPath = ArtifactReference("$prefix/source/client_plan.pb", "")
      val targetPath = "$prefix/result.ckpt"
      val task = parseTask(serverPlanPath, agentPlanPath, initPath, targetPath, storageSpec)

      log.info("json: {}", parser.writeValueAsString(task))
      log.info("Starting federated compute task: {}", task)
      val status = driver.createTask(task)
      log.info("Task created: {}", status.taskId)
      if (wait) {
        Wait.waitForTask(status.taskId, driver, storage, dumpPath)
      }
    }
  }

  private fun parseTask(
    serverPlan: ArtifactReference,
    agentPlan: ArtifactReference,
    checkpoint: ArtifactReference,
    target: String,
    storage: ArtifactStorageSpec.Gcs
  ): FederatedTask {
    val template = parser.readValue<FederatedTask>(File(taskPath))
    return template.copy(
      storage = storage,
      computation = template.computation.copy(
        serverPlan = serverPlan,
        agentPlan = agentPlan,
        sourceCheckpoint = checkpoint,
        targetCheckpoint = target,
      )
    )
  }
}
