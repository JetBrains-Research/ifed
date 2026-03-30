package org.jetbrains.ifed.tool

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.core.FileAppender
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.withOverride
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.factory.parseStorageFromEnv
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.DataAvailabilityPolicy
import org.jetbrains.ifed.driver.api.http.Computation
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.*
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory

@OptIn(ExperimentalCli::class)
class TaskRunCmd : Subcommand("run", "Run federated compute task with optional simulation") {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(TaskRunCmd::class.java)
    const val YELLOW = "\u001B[33m"
    const val RESET = "\u001B[0m"
    private val SERVER_ALIASES = mapOf(
      "stgn" to "https://stgn.ifed.jbf.app",
    )
  }

  private val taskDirPath by argument(
    ArgType.String,
    fullName = "task-dir",
    description = "Directory containing Kotlin files",
  )

  private val server by option(
    ArgType.String,
    fullName = "server",
    description = "IFED server endpoint",
  )

  private val wait by option(
    ArgType.Boolean,
    fullName = "wait",
    description = "Wait for task completion",
  ).default(true)

  private val input by option(
    ArgType.String,
    fullName = "in",
    shortName = "i",
    description = "path to init state file",
  )

  private val output by option(
    ArgType.String,
    fullName = "out",
    shortName = "o",
    description = "path to result state file",
  )

  private val noCleanup by option(
    ArgType.Boolean,
    fullName = "no-cleanup",
    description = "Do not delete temporary files after task completion [in simulation mode only]"
  ).default(false)

  private val depsDir by option(
    ArgType.String,
    fullName = "deps-dir",
    description = "Local dependencies directory [in simulation mode only]",
  )

  private val yaml: ObjectMapper = ObjectMapper(YAMLFactory()).registerKotlinModule()
  private val runId = UUID.randomUUID().toString()
  private val runDir by lazy { Path.of(taskDirPath, "runs", runId) }
  private val storageOverride = parseStorageFromEnv()?.apply {
    println("${YELLOW}Artifact storage will be overridden: $this${RESET}")
  }

  override fun execute() = runBlocking {
    val taskDir = Path.of(taskDirPath)
    runDir.createDirectories()
    setLogDir(runDir)
    val tmpDir = Files.createTempDirectory("ifed-run-")
    try {
      val plan = makePlan(taskDir, tmpDir)
      val taskSpec = parseTaskSpec(taskDir)
      makeEnv(taskDir, plan.simulationHint).use { env ->
        env.start()
        val task = makeTask(taskSpec, plan, env)
        runTask(env.driver, task, wait = env.wait)
      }
    } finally {
      tmpDir.toFile().deleteRecursively()
    }
  }

  private fun parseTaskSpec(taskDir: Path): TaskSpec {
    val taskYaml = taskDir.resolve("task.yaml")
    if (isAllComments(taskYaml)) return TaskSpec()
    return yaml.readValue(taskYaml.toFile(), TaskSpec::class.java) ?: TaskSpec()
  }

  private fun makeEnv(taskDir: Path, hint: String): RunEnvironment {
    val serverEndpoint = server?.let { SERVER_ALIASES[it] ?: it }
    if (serverEndpoint != null) {
      return ExternalEnvironment(serverEndpoint, wait)
    }

    if (hint.isNotEmpty()) println("${YELLOW}$hint${RESET}")
    val depsStorage = depsDir?.let { ArtifactStorageSpec.Fs(rootDir = Path.of(it)) }
    return SimulationEnvironment(taskDir.resolve("simulation.yaml"), runDir, !noCleanup, output, depsStorage)
  }

  private fun makePlan(taskDir: Path, tmpDir: Path): TaskPlan {
    if (!taskDir.exists() || !taskDir.isDirectory()) {
      error("Directory '$taskDirPath' does not exist or is not a directory")
    }

    val typeFile = taskDir.resolve("type")
    if (!typeFile.exists()) {
      error("File 'type' not found in directory '$taskDirPath'")
    }

    val engineType = ExecutionEngineType.valueOf(typeFile.toFile().readText().trim())
    return TaskPlan.create(taskDir, engineType, tmpDir)
  }

  private suspend fun runTask(driver: DriverApi, task: FederatedTask, wait: Boolean) {
    val status = driver.createTask(task)
    println("Task created: ${status.taskId}")
    status.taskUrl?.let { println("Task URL: $it") }
    if (wait) {
      val outPath = output ?: runDir.resolve("${status.taskId}.state").toString()
      TaskWaitCmd.waitForTask(status.taskId, driver, outPath, storageOverride)
    }
  }

  private suspend fun makeTask(taskSpec: TaskSpec, plan: TaskPlan, env: RunEnvironment): FederatedTask {
    val datasetFields = plan.datasetFields()
    log.debug("Extracted dataset fields from federate function: {}", datasetFields)
    val dataAvailabilityPolicies = when {
      taskSpec.datasets != null -> {
        taskSpec.datasets.mapNotNull { spec ->
          if (spec.builder != null && spec.base == null) {
            // Generator dataset (builder, no base) — no physical data needed
            return@mapNotNull null
          }
          val policyName = spec.base?.name ?: spec.name
          val policyVersion = spec.base?.version ?: spec.version
          val fieldKey = spec.alias ?: spec.name
          val fields = datasetFields[fieldKey] ?: datasetFields[spec.name] ?: emptyMap()
          DataAvailabilityPolicy(policyName, policyVersion, spec.minCount, fields)
        }
      }

      datasetFields.isNotEmpty() -> datasetFields.map { (name, fields) ->
        DataAvailabilityPolicy(name, null, 1, fields)
      }

      else -> emptyList()
    }

    val rawInitPath = input?.let { Path.of(it) } ?: taskSpec.init
    val initPath = rawInitPath?.let { plan.prepareInitState(it) }
    val artifacts = uploadArtifacts(env.driver, plan, initPath)
    return FederatedTask(
      population = Population(
        name = taskSpec.population,
        cardinality = taskSpec.cardinality,
        version = VersionRange.of(taskSpec.version ?: "*")
      ),
      computation = Computation(
        engine = ComputationEngine(type = plan.engine),
        workDir = "",
        serverPlan = artifacts.serverPlanRef,
        agentPlan = artifacts.agentPlanRef,
        sourceState = artifacts.stateRef,
        policy = ComputationPolicy(
          dataAvailability = dataAvailabilityPolicies,
          assignSeparation = AssignSeparationPolicy(taskSpec.assignSeparation?.iterationDelta ?: 0),
          require = taskSpec.require ?: Requirements(),
        ),
      ),
      iterationCount = taskSpec.iterations.toLong(),
    )
  }

  private fun setLogDir(dir: Path) {
    val ctx = LoggerFactory.getILoggerFactory() as LoggerContext
    val appender = ctx.getLogger("ROOT").getAppender("FILE") as? FileAppender<*> ?: return
    appender.stop()
    appender.file = dir.resolve("ifed.log").toString()
    appender.start()
  }

  private suspend fun uploadArtifacts(driverApi: DriverApi, plan: TaskPlan, statePath: Path?): UploadedArtifacts {
    val planArtifacts = plan.serialize()
    val serverPlanName = "server_${plan.filename}"
    val agentPlanName = "agent_${plan.filename}"
    val artifacts = mutableMapOf(
      serverPlanName to planArtifacts.serverPlan,
      agentPlanName to planArtifacts.agentPlan,
    )
    val stateName = statePath?.fileName?.toString()
    if (stateName != null) {
      require(statePath.exists()) { "Init state path does not exist" }
      artifacts[stateName] = statePath
    }

    val response = driverApi.getUploads(artifacts.keys.toList())
    val refs = createArtifactStorage(response.storage.withOverride(storageOverride)).use { storage ->
      response.uploads.mapValues { (name, upload) ->
        println("Uploading $name...")
        val path = artifacts[name] ?: throw IllegalStateException("Artifact path not found: $name")
        storage.upload(path, upload.uploadUri).copy(path = upload.path)
      }
    }

    return UploadedArtifacts(
      serverPlanRef = refs[serverPlanName] ?: throw IllegalStateException("Upload failed for '$serverPlanName'"),
      agentPlanRef = refs[agentPlanName] ?: throw IllegalStateException("Upload failed for '$agentPlanName'"),
      stateRef = stateName?.let { refs[stateName] ?: throw IllegalStateException("Upload failed for '$stateName'") }
    )
  }
}
