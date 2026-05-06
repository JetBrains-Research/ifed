package org.jetbrains.ifed.tool

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.core.FileAppender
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
import org.jetbrains.ifed.engine.pytorch.common.PytorchPaths
import org.jetbrains.ifed.executor.client.ExecutorClient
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
  }

  private val taskDirPath by argument(
    ArgType.String,
    fullName = "task-dir",
    description = "Task directory",
  )

  private val server by option(
    ArgType.String,
    fullName = "server",
    description = "IFED server alias or URL",
  )

  private val noWait by option(
    ArgType.Boolean,
    fullName = "no-wait",
    description = "Do not wait for task completion (fire-and-forget)",
  ).default(false)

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

  private val plain by option(
    ArgType.Boolean,
    fullName = "plain",
    description = "plain (non-TUI) output while waiting for task completion",
  ).default(false)

  private val runId = UUID.randomUUID().toString().take(7)
  private val runDir by lazy { Path.of(taskDirPath, "runs", runId) }
  private val storageOverride = parseStorageFromEnv()?.apply {
    println("${YELLOW}Artifact storage will be overridden: $this${RESET}")
  }

  override fun execute() = runBlocking {
    val taskDir = Path.of(taskDirPath)
    runDir.createDirectories()
    setLogDir(runDir)
    val tmpDir = Files.createTempDirectory("ifed-run-")
    val plan = makePlan(taskDir, tmpDir)
    val taskSpec = parseTaskSpec(taskDir)
    // Print log path and plan-specific hint *before* the screen takes over, so they
    // stay above the frame and don't dictate the panel width.
    println("Logs: ${runDir.resolve("ifed.log")}")
    if (plan.simulationHint.isNotEmpty()) println("$YELLOW${plan.simulationHint}$RESET")
    TaskRunningScreen(plain = plain).use { screen ->
      try {
        screen.toolPhase("Compiling plan")
        val planArtifacts = plan.serialize()
        val env = makeEnv(taskDir)
        if (env is ExternalEnvironment && plan is PytorchTaskPlan) {
          screen.toolPhase("Checking plan deps against server catalog")
          val serverAlias = server ?: error("server alias missing for ExternalEnvironment")
          checkPytorchDrift(taskDir, resolveServer(serverAlias), serverAlias)
        }
        val shutdownHook = Thread {
          // Stop the live ticker before printing anything, otherwise the next tick
          // races with the terminal's `^C` echo and re-paints the panel on a
          // misaligned cursor (the panel appears to "move down").
          runCatching { screen.cancelUpdates() }
          runCatching { println("\nShutting down...") }
          runCatching { env.close() }
          // Kill any surviving worker processes
          ProcessHandle.current().descendants().forEach { it.destroyForcibly() }
        }
        Runtime.getRuntime().addShutdownHook(shutdownHook)
        try {
          screen.toolPhase("Starting environment")
          env.start()
          val task = makeTask(taskSpec, plan, planArtifacts, env, screen)
          runTask(env.driver, task, env.wait, screen)
        } finally {
          env.close()
          Runtime.getRuntime().removeShutdownHook(shutdownHook)
        }
      } finally {
        tmpDir.toFile().deleteRecursively()
      }
    }
  }


  private fun makeEnv(taskDir: Path): RunEnvironment {
    val serverEndpoint = server?.let { resolveServer(it) }
    if (serverEndpoint != null) {
      return ExternalEnvironment(serverEndpoint, !noWait)
    }
    val depsStorage = depsDir?.let { ArtifactStorageSpec.Fs(rootDir = Path.of(it)) }
    return SimulationEnvironment(taskDir.resolve("simulation.yaml"), runDir, !noCleanup, output, depsStorage)
  }

  private fun makePlan(taskDir: Path, tmpDir: Path): TaskPlan {
    if (!taskDir.exists() || !taskDir.isDirectory()) {
      error("Directory '$taskDirPath' does not exist or is not a directory")
    }
    return TaskPlan.create(taskDir, TaskPlan.parseEngineType(taskDir), tmpDir)
  }

  private suspend fun runTask(driver: DriverApi, task: FederatedTask, wait: Boolean, screen: TaskRunningScreen) {
    val status = driver.createTask(task)
    screen.taskCreated(status.taskId, status.taskUrl)
    if (!noWait) {
      val outPath = output ?: runDir.resolve("result.state").toString()
      TaskWaitCmd.waitForTask(status.taskId, driver, outPath, storageOverride, screen)
    }
  }

  private suspend fun makeTask(
    taskSpec: TaskSpec,
    plan: TaskPlan,
    planArtifacts: PlanArtifacts,
    env: RunEnvironment,
    screen: TaskRunningScreen,
  ): FederatedTask {
    val datasetFields = plan.datasetFields()
    log.debug("Extracted dataset fields from federate function: {}", datasetFields)
    val dataAvailabilityPolicies = when {
      taskSpec.datasets != null -> {
        taskSpec.datasets.forEach { spec -> validateSlice(spec, datasetFields) }
        taskSpec.datasets.mapNotNull { spec ->
          val fieldKey = spec.alias ?: spec.name
          val fields = datasetFields[fieldKey] ?: datasetFields[spec.name] ?: return@mapNotNull null
          DataAvailabilityPolicy(spec.name, spec.version, spec.minCount, fields, spec.slice)
        }
      }

      datasetFields.isNotEmpty() -> datasetFields.map { (name, fields) ->
        DataAvailabilityPolicy(name, null, 1, fields, null)
      }

      else -> emptyList()
    }

    val rawInitPath = input?.let { Path.of(it) } ?: taskSpec.init
    val initPath = rawInitPath?.let { plan.prepareInitState(it) }
    val artifacts = uploadArtifacts(env.driver, planArtifacts, plan.filename, initPath, screen)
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

  private suspend fun uploadArtifacts(
    driverApi: DriverApi,
    planArtifacts: PlanArtifacts,
    planFilename: String,
    statePath: Path?,
    screen: TaskRunningScreen,
  ): UploadedArtifacts {
    val serverPlanName = "server_$planFilename"
    val agentPlanName = "agent_$planFilename"
    val artifacts = mutableMapOf(
      serverPlanName to planArtifacts.serverPlan,
      agentPlanName to planArtifacts.agentPlan,
    )
    val stateName = statePath?.fileName?.toString()
    if (stateName != null) {
      require(statePath.exists()) { "Init state path does not exist" }
      artifacts[stateName] = statePath
    }

    screen.toolPhase("Uploading artifacts: ${artifacts.keys.joinToString(", ")}")
    val response = driverApi.getUploads(artifacts.keys.toList())
    val refs = createArtifactStorage(response.storage.withOverride(storageOverride)).use { storage ->
      response.uploads.mapValues { (name, upload) ->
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

/**
 * Detect drift between the locally-installed venv and the server catalog at
 * `--server $alias`. Imports `plan.py` in the task's venv to figure out which
 * packages it actually depends on, then compares each `(name, version)` against
 * the server's catalog. Mismatches and unknowns abort the run with a message
 * pointing at `ifed task init`.
 */
internal suspend fun checkPytorchDrift(taskDir: Path, serverUrl: String, serverAlias: String) {
  val sharedVenv = PytorchPaths.requirePytorchVenv()
  val venvPython = sharedVenv.resolve("bin/python")
  if (!venvPython.exists()) {
    error(
      "PyTorch venv not found at $sharedVenv. " +
        "Run `ifed task init $taskDir --server $serverAlias` first."
    )
  }
  val used = PlanDepsProbe.probe(venvPython, taskDir)
  val catalog = ExecutorClient(serverUrl).use { it.fetchCatalog() }
  val driftMessage = computeDriftMessage(used, catalog.pytorch, taskDir, serverAlias)
  if (driftMessage != null) error(driftMessage)
}

/**
 * Pure helper: given the set of packages actually used by the plan and the
 * server's pytorch catalog, return a human-readable drift report or `null` if
 * there is no drift.
 *
 * Separated from [checkPytorchDrift] so it can be exercised in unit tests
 * without starting a Python subprocess or an HTTP server.
 */
internal fun computeDriftMessage(
  used: Set<PlanDepsProbe.UsedPackage>,
  catalog: Map<String, String>,
  taskDir: Path,
  serverAlias: String,
): String? {
  val mismatches = used.filter { (name, version) ->
    val catalogVersion = catalog[name]
    catalogVersion != null && catalogVersion != version
  }
  val unknowns = used.filter { (name, _) -> !catalog.containsKey(name) }
  if (mismatches.isEmpty() && unknowns.isEmpty()) return null

  val sb = StringBuilder()
  sb.appendLine("Your task uses package versions that don't match the $serverAlias environment:")
  sb.appendLine()
  for ((name, version) in mismatches) {
    sb.appendLine("  $name:  $version (local) -> ${catalog[name]} ($serverAlias)")
  }
  for ((name, version) in unknowns) {
    sb.appendLine("  $name:  $version (local) -> not in $serverAlias catalog")
  }
  sb.appendLine()
  sb.appendLine("Run `ifed task init $taskDir --server $serverAlias` to update your venv.")
  return sb.toString()
}

internal fun validateSlice(spec: TaskDatasetSpec, datasetFields: Map<String, Map<String, String>>) {
  val slice = spec.slice ?: return
  require(slice > 0) { "slice must be positive: dataset=${spec.name}, slice=$slice" }
  require(slice >= spec.minCount) {
    "slice must be >= minCount: dataset=${spec.name}, slice=$slice, minCount=${spec.minCount}"
  }
  val fieldKey = spec.alias ?: spec.name
  require(datasetFields[fieldKey] != null || datasetFields[spec.name] != null) {
    "slice is only supported on physical datasets: dataset=${spec.name}. " +
      "Builders inherit slicing from their source dataset; generators use their own " +
      "stopping logic and IFED_GENERATOR_LIMIT."
  }
}
