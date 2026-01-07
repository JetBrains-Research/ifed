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
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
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

  val wait by option(ArgType.Boolean, fullName = "wait", description = "Wait for the task to finish").default(false)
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
    val init = ByteString(File(initPath).readBytes())
    val task = parser.readValue<FederatedTask>(File(taskPath))
    runBlocking {
      val storage = createArtifactStorage(task.storage)
      storage.write("source/plan.pb", plan).also {
        log.info("Plan written to ${storage.readAccess(it).target}")
      }

      storage.write("source/init.ckpt", init).also {
        log.info("Checkpoint written to ${storage.readAccess(it).target}")
      }

      log.info("json: {}", parser.writeValueAsString(task))
      log.info("Starting federated compute task: {}", task)
      val status = driver.createTask(task)
      log.info("Task created: {}", status.taskId)
      if (wait) {
        Wait.waitForTask(status.taskId, driver, dumpPath)
      }
    }
  }
}
