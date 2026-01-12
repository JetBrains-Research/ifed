package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.agent.hive.parseAgents
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.GOOGLE_CLOUD_STORAGE_URL
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.driver.api.http.*
import org.jetbrains.ifed.driver.client.DriverClient
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.Version
import org.jetbrains.ifed.population.VersionRange
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.absolute
import kotlin.io.path.exists
import kotlin.io.path.isDirectory

interface RunEnvironment : AutoCloseable {
  val driver: DriverApi
  val storage: ArtifactStorageSpec
  val wait: Boolean

  fun start()
}

class ExternalEnvironment(
  driverAddr: String,
  storageAddr: String = GOOGLE_CLOUD_STORAGE_URL,
  bucketName: String = "ifed-storage",
  projectId: String = "test-project",
  override val wait: Boolean
) : RunEnvironment {
  companion object {
    private val log = LoggerFactory.getLogger(Simulator::class.java)
  }

  override val driver = DriverClient(driverAddr)

  override val storage: ArtifactStorageSpec = ArtifactStorageSpec.Gcs(
    bucketName = "ifed-storage",
    endpoint = storageAddr,
    prefix = "ifed",
    projectId = TODO(),
  )

  override fun start() {
    log.info("External environment initialized")
  }

  override fun close() {}
}

// todo: move to sep file
class SimulationEnvironment(agentsConfig: Path) : RunEnvironment {
  companion object {
    private val log = LoggerFactory.getLogger(Simulator::class.java)
  }

  private val workDir = Files.createTempDirectory("ifed-simulator-")
  override val driver = Simulator(workDir, parseAgents(agentsConfig.toFile()))
  override val storage: ArtifactStorageSpec = ArtifactStorageSpec.Fs(workDir)
  override val wait: Boolean = true

  override fun start() {
    log.info("Start simulation")
    driver.start()
  }

  override fun close() {
    driver.close()
    workDir.toFile().deleteRecursively()
  }
}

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

  private val storage by option(
    ArgType.String,
    fullName = "storage",
    description = "Artifact storage endpoint or local dir path",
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
  ).default("result.state")

  private val yaml: ObjectMapper = ObjectMapper(YAMLFactory())
    .registerKotlinModule()

  override fun execute() = runBlocking {
    val taskDir = Path.of(taskDirPath)
    val planTraits = makePlan(taskDir)
    val taskSpec = parseTaskSpec(taskDir)
    try {
      makeEnv(taskDir, taskSpec).use {
        it.start()
        val task = makeTask(taskSpec, planTraits, it.storage)
        runTask(it.driver, task, wait = it.wait)
      }
    } catch (e: Exception) {
      log.error("Task execution failed", e)
      throw e
    }
  }

  private fun parseTaskSpec(taskDir: Path) =
    yaml.readValue(taskDir.resolve("task.yaml").toFile(), TaskSpec::class.java)

  private fun makeEnv(taskDir: Path, taskSpec: TaskSpec): RunEnvironment {
    if (driver != null) {
      // todo: parse task yaml and extract storage info
      return ExternalEnvironment(driver!!, storage ?: "", bucketName = "", projectId = "", wait)
    }

    return SimulationEnvironment(taskDir.resolve("agents.yaml"))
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
    var status = driver.createTask(task)
    log.info("Task created: ${status.taskId}")
    if (!wait) {
      return
    }

    log.info("Waiting for task completion...")
    while (!status.isFinished()) {
      status = driver.getTaskStatus(status.taskId)
      delay(1000)
    }

    if (status.error != null) {
      throw RuntimeException("Task failed: ${status.error}")
    }

    val storage = createArtifactStorage(status.result!!.storage)
    storage.download(status.result!!.targetState, Path.of(output).absolute())
    log.info("Result written to $output")
  }

  private suspend fun makeTask(
    taskSpec: TaskSpec,
    plan: TaskPlan,
    storageSpec: ArtifactStorageSpec
  ): FederatedTask {
    val storage = createArtifactStorage(storageSpec)
    val planRef = storage.write("plan.jar", plan.serialize())
    return FederatedTask(
      population = Population(
        name = taskSpec.population,
        cardinality = taskSpec.cardinality,
        version = parseVersionRange(taskSpec)
      ),
      computation = Computation(
        engine = ComputationEngine(type = plan.engine),
        workDir = "tmp",
        serverPlan = planRef,
        agentPlan = planRef,
        sourceState = taskSpec.init?.let { storage.upload(it, "init.st") } ?: ArtifactReference(
          path = "",
          checksum = ""
        ),
        targetState = "result.st",
        policy = ComputationPolicy(
          dataAvailability = taskSpec.dataAvailability?.let { DataAvailabilityPolicy(it.dataset, it.minCount) },
          assignSeparation = taskSpec.assignSeparation?.let { AssignSeparationPolicy(it.iterationDelta) }
        ),
      ),
      storage = storageSpec,
      iterationCount = taskSpec.iterations.toLong()
    )
  }

  private fun parseVersionRange(config: TaskSpec) = if (config.version != null) { // todo: make optional
    if (config.version.contains("..")) {
      val parts = config.version.split("..")
      VersionRange.of(parts[0], parts[1])
    } else {
      VersionRange.of(config.version)
    }
  } else {
    VersionRange(
      min = Version.parse("0.0.0"),
      max = Version.parse("9999.9999.9999")
    )
  }
}
