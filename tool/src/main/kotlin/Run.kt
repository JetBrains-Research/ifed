package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import kotlinx.coroutines.runBlocking
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.withOverride
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.factory.parseStorageFromEnv
import org.jetbrains.ifed.driver.api.http.*
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.kotlin.ParsedPlan
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Path
import java.util.*
import kotlin.io.path.exists
import kotlin.io.path.inputStream
import kotlin.io.path.isDirectory

@OptIn(ExperimentalCli::class)
class Run : Subcommand("run", "Run federated compute task with optional simulation") {
  companion object {
    val log: Logger = LoggerFactory.getLogger(Run::class.java)
    const val YELLOW = "\u001B[33m"
    const val RESET = "\u001B[0m"
  }

  private val taskDirPath by argument(
    ArgType.String,
    fullName = "task-dir",
    description = "Directory containing Kotlin files",
  )

  private val driver by option(
    ArgType.String,
    fullName = "driver",
    description = "Driver server endpoint",
  )

  private val wait by option(
    ArgType.Boolean,
    fullName = "wait",
    description = "Wait for task completion",
  ).default(true)

  // todo: add --in with init state

  private val output by option(
    ArgType.String,
    fullName = "out",
    description = "path to result file",
  )

  private val noCleanup by option(
    ArgType.Boolean,
    fullName = "no-cleanup",
    description = "Do not delete temporary files after task completion [in simulation mode only]"
  ).default(false)

  private val yaml: ObjectMapper = ObjectMapper(YAMLFactory()).registerKotlinModule()
  private val runId = UUID.randomUUID().toString()
  private val runDir by lazy { Path.of(taskDirPath, "runs", runId) }
  private val storageOverride = parseStorageFromEnv()?.apply {
    println("${YELLOW}Artifact storage will be overridden: $this${RESET}")
  }

  override fun execute() = runBlocking {
    val taskDir = Path.of(taskDirPath)
    val planTraits = makePlan(taskDir)
    val taskSpec = parseTaskSpec(taskDir)
    try {
      makeEnv(taskDir).use { env ->
        env.start()
        val task = makeTask(taskSpec, planTraits, env)
        runTask(env.driver, task, wait = env.wait)
      }
    } catch (e: Exception) {
      log.error("Task execution failed", e)
      throw e
    }
  }

  private fun parseTaskSpec(taskDir: Path) =
    yaml.readValue(taskDir.resolve("task.yaml").toFile(), TaskSpec::class.java)

  private fun makeEnv(taskDir: Path): RunEnvironment {
    val driverEndpoint = driver
    if (driverEndpoint != null) {
      return ExternalEnvironment(driverEndpoint, wait)
    }

    return SimulationEnvironment(taskDir.resolve("agents.yaml"), runDir, !noCleanup, output)
  }

  private fun makePlan(taskDir: Path): TaskPlan {
    if (!taskDir.exists() || !taskDir.isDirectory()) {
      error("Directory '$taskDirPath' does not exist or is not a directory")
    }

    val typeFile = taskDir.resolve("type")
    if (!typeFile.exists()) {
      error("File 'type' not found in directory '$taskDirPath'")
    }

    val engineType = ExecutionEngineType.valueOf(typeFile.toFile().readText().trim())
    return TaskPlan.create(taskDir, engineType)
  }

  private suspend fun runTask(driver: DriverApi, task: FederatedTask, wait: Boolean) {
    val status = driver.createTask(task)
    log.info("Task created: ${status.taskId}")
    status.taskUrl?.let { url ->
      log.info("Task status: $url")
    }
    if (wait) {
      val outPath = output ?: runDir.resolve("${status.taskId}.state").toString()
      Wait.waitForTask(status.taskId, driver, outPath, storageOverride)
    }
  }

  private suspend fun makeTask(taskSpec: TaskSpec, plan: TaskPlan, env: RunEnvironment): FederatedTask {
    val planBytes = plan.serialize()
    val datasetNames = if (plan.engine == ExecutionEngineType.KOTLIN) {
      val parsedPlan = ParsedPlan(planBytes)
      val names = parsedPlan.getDatasetNames()
      log.debug("Extracted dataset names from federate function: {}", names)
      names
    } else {
      // todo: support for other languages
      emptyList()
    }

    val dataAvailabilityPolicies = when {
      taskSpec.dataAvailability != null -> taskSpec.dataAvailability.map {
        DataAvailabilityPolicy(it.dataset, it.minCount)
      }

      datasetNames.isNotEmpty() -> datasetNames.map {
        DataAvailabilityPolicy(it, 1)
      }

      else -> emptyList()
    }

    val artifacts = uploadArtifacts(env.driver, plan.filename, planBytes, taskSpec.init)
    return FederatedTask(
      population = Population(
        name = taskSpec.population,
        cardinality = taskSpec.cardinality,
        version = VersionRange.of(taskSpec.version ?: "*")
      ),
      computation = Computation(
        engine = ComputationEngine(type = plan.engine),
        workDir = "",
        serverPlan = artifacts.planRef,
        agentPlan = artifacts.planRef,
        sourceState = artifacts.stateRef,
        policy = ComputationPolicy(
          dataAvailability = dataAvailabilityPolicies,
          assignSeparation = AssignSeparationPolicy(taskSpec.assignSeparation?.iterationDelta ?: 0)
        ),
      ),
      iterationCount = taskSpec.iterations.toLong(),
    )
  }

  suspend fun uploadArtifacts(
    driverApi: DriverApi,
    planName: String,
    planBytes: ByteString,
    statePath: Path?
  ): UploadedArtifacts {
    val artifacts = mutableMapOf(
      planName to ByteArrayInputStream(planBytes.toByteArray()) as InputStream,
    )

    val stateName = statePath?.fileName?.toString()
    if (stateName != null) {
      require(statePath.exists()) { "Init state path does not exist" }
      artifacts[stateName] = statePath.inputStream()
    }

    val response = driverApi.getUploads(artifacts.keys.toList())
    val refs = createArtifactStorage(response.storage.withOverride(storageOverride)).use { storage ->
      response.uploads.mapValues { (name, upload) ->
        log.info("Uploading $name...")
        val stream = artifacts[name] ?: throw IllegalStateException("Artifact stream not found: $name")
        val content = ByteString(stream.readBytes()) // todo: rm
        storage.write(upload.uploadUri, upload.path, content)
      }
    }

    val planRef = refs[planName]
      ?: throw IllegalStateException("Plan upload failed: no reference returned for '$planName'")
    val stateRef = stateName?.let { name ->
      refs[name] ?: throw IllegalStateException("State upload failed: no reference returned for '$name'")
    }
    return UploadedArtifacts(planRef = planRef, stateRef = stateRef)
  }
}
