package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.driver.api.http.*
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.kotlin.ParsedPlan
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.Version
import org.jetbrains.ifed.population.VersionRange
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.*
import kotlin.io.path.exists
import kotlin.io.path.isDirectory

@OptIn(ExperimentalCli::class)
class Run : Subcommand("run", "Run federated compute task with optional simulation") {
  companion object {
    val log: Logger = LoggerFactory.getLogger(Run::class.java)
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

  override fun execute() = runBlocking {
    val taskDir = Path.of(taskDirPath)
    val planTraits = makePlan(taskDir)
    val taskSpec = parseTaskSpec(taskDir)
    try {
      makeEnv(taskDir).use {
        it.start()
        val task = makeTask(taskSpec, planTraits, it.storageConfig)
        runTask(it.driver, task, wait = it.wait, it.storageConfig)
      }
    } catch (e: Exception) {
      log.error("Task execution failed", e)
      throw e
    }
  }

  private fun parseTaskSpec(taskDir: Path) =
    yaml.readValue(taskDir.resolve("task.yaml").toFile(), TaskSpec::class.java)

  private fun makeEnv(taskDir: Path): RunEnvironment {
    if (driver != null) {
      return ExternalEnvironment(driver!!, wait)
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

  private suspend fun runTask(driver: DriverApi, task: FederatedTask, wait: Boolean, storageSpec: ArtifactStorageSpec) {
    val status = driver.createTask(task)
    log.info("Task created: ${status.taskId}")
    status.taskUrl?.let { url ->
      log.info("Task status: $url")
    }
    if (wait) {
      val outPath = output ?: runDir.resolve("${status.taskId}.state").toString()
      Wait.waitForTask(status.taskId, driver, storageSpec, outPath)
    }
  }

  private suspend fun makeTask(
    taskSpec: TaskSpec,
    plan: TaskPlan,
    externalStorageSpec: ArtifactStorageSpec,
  ): FederatedTask {
    val externalStorage = createArtifactStorage(externalStorageSpec)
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

    val assignSeparationPolicy = taskSpec.assignSeparation
      ?.let { AssignSeparationPolicy(it.iterationDelta) }
      ?: AssignSeparationPolicy(0)

    val initState = taskSpec.init?.let { externalStorage.upload(it, "$runId/init.st") } ?: ArtifactReference("", "")
    val planRef = externalStorage.write(runDir.resolve("plan.jar").toString(), planBytes)
    log.info("Plan uploaded: ${planRef.path}")
    return FederatedTask(
      population = Population(
        name = taskSpec.population,
        cardinality = taskSpec.cardinality,
        version = parseVersionRange(taskSpec)
      ),
      computation = Computation(
        engine = ComputationEngine(type = plan.engine),
        workDir = "",
        serverPlan = planRef,
        agentPlan = planRef,
        sourceState = initState,
        targetState = "",
        policy = ComputationPolicy(
          dataAvailability = dataAvailabilityPolicies,
          assignSeparation = assignSeparationPolicy
        ),
      ),
      iterationCount = taskSpec.iterations.toLong(),
      storage = null  // Will be set server-side
    )
  }

  private fun parseVersionRange(config: TaskSpec) = if (config.version != null) { // todo: make optional
    // Examples:
    // 1.2.3 => VersionRange(1.2.3, 1.2.3)
    // 1.2.* => VersionRange(1.2.0, 1.2.INT_MAX)
    // 1.2.3.. => VersionRange(1.2.3, INT_MAX.INT_MAX.INT_MAX)
    // ..1.2.3 => VersionRange(0.0.0, 1.2.3)
    // * => VersionRange(0.0.0, INT_MAX.INT_MAX.INT_MAX)
    if (config.version.contains("..")) {
      val parts = config.version.split("..")
      VersionRange.of(parts[0], parts[1])
    } else {
      VersionRange.of(config.version)
    }
  } else {
    VersionRange(
      min = Version.parse("0.0.0"),
      max = Version.parse("99999.99999.99999")
    )
  }
}
