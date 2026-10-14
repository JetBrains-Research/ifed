package org.jetbrains.ifed.tool

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.core.FileAppender
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.withOverride
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.factory.parseStorageFromEnv
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.DataAvailabilityPolicy
import org.jetbrains.ifed.common.types.MetricsSpec
import org.jetbrains.ifed.driver.api.http.Computation
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.isFinished
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.common.std.csvOrNull
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.jetbrains.ifed.common.std.resourceOrNull
import org.jetbrains.ifed.population.VersionRange
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.*
import kotlin.io.path.absolute
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory

@OptIn(ExperimentalCli::class)
class TaskRunCmd : Subcommand("run", "Run federated compute task with optional simulation") {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(TaskRunCmd::class.java)

    private const val MAX_POLL_RETRIES = 5

    // Stand-ins for validation, which does not look at artifact references.
    private val EMPTY_REF = ArtifactReference("", "")

    suspend fun waitForTask(
      taskId: String,
      driver: DriverApi,
      output: String,
      storageOverride: ArtifactStorageSpec?,
      screen: TaskRunningScreen,
      controller: TaskAbortController,
      plan: TaskPlan? = null,
    ) {
      var status = driver.getTaskStatus(taskId)
      screen.render(status)
      var consecutiveErrors = 0
      while (!status.isFinished()) {
        controller.awaitTick(1000)
        if (controller.pressed()) controller.handleInterrupt(driver)
        try {
          status = driver.getTaskStatus(taskId)
          consecutiveErrors = 0
        } catch (e: Exception) {
          consecutiveErrors++
          if (consecutiveErrors >= MAX_POLL_RETRIES) throw e
          log.warn("Poll failed (attempt $consecutiveErrors/$MAX_POLL_RETRIES): ${e.message}")
          delay(2000L * consecutiveErrors)
        }
        screen.render(status)
      }
      screen.finalize(status)

      // Task was cancelled/terminated (by this CLI or another client): no result to fetch.
      if (status.cancelled) return

      if (status.error != null) {
        throw RuntimeException("Task failed: ${status.error}")
      }

      val result = status.result ?: throw RuntimeException("Task result is missing")
      val outDir = Path.of(output).absolute()
      outDir.createDirectories()
      val statePath = outDir.resolve("result.state")
      log.info("Fetching result to {}", outDir)
      createArtifactStorage(result.storage.withOverride(storageOverride)).use { storage ->
        storage.download(result.targetState, statePath)
      }
      plan?.export(statePath, outDir)
      screen.setResultPath(output)
    }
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
    shortName = "s",
    description = serverOptionHelp(simulation = true),
  )

  private val workspace by option(
    ArgType.String,
    fullName = "workspace",
    shortName = "w",
    description = "workspace root directory",
  )

  private val noWait by option(
    ArgType.Boolean,
    fullName = "no-wait",
    description = "Do not wait for task completion (fire-and-forget)",
  ).default(false)

  private val input by option(
    ArgType.String,
    fullName = "input",
    shortName = "i",
    description = "directory the plan compiles in: the model's __init__, init() and the callbacks read their files relative to it",
  )

  private val output by option(
    ArgType.String,
    fullName = "output",
    shortName = "o",
    description = "result directory (receives the plan's export() output)",
  )

  private val noCleanup by option(
    ArgType.Boolean,
    fullName = "no-cleanup",
    description = "Do not delete temporary files after task completion [in simulation mode only]"
  ).default(false)

  private val plain by option(
    ArgType.Boolean,
    fullName = "plain",
    description = "plain (non-TUI) output while waiting for task completion",
  ).default(false)

  private val resume by option(
    ArgType.String,
    fullName = "resume",
    description = "attach to an existing task by id and wait for its result instead of creating a new one (needs a remote --server)",
  )

  // task.yaml overrides: each flag, when set, takes precedence over the corresponding task.yaml field.
  private val population by option(ArgType.String, fullName = "population", description = "population uri [overrides task.yaml]")
  private val cardinality by option(ArgType.Int, fullName = "cardinality", description = "agents per iteration [overrides task.yaml]")
  private val taskVersion by option(ArgType.String, fullName = "version", description = "agent version range spec [overrides task.yaml]")
  private val iterations by option(ArgType.Int, fullName = "iterations", description = "iteration count [overrides task.yaml]")
  private val assignSeparation by option(ArgType.Int, fullName = "assign-separation", description = "minimum iteration delta between an agent's participations [overrides task.yaml]")
  private val cpuCount by option(ArgType.Int, fullName = "cpu-count", description = "minimum agent CPU cores [overrides task.yaml]")
  private val memoryMb by option(ArgType.Int, fullName = "memory-mb", description = "minimum agent RAM (MB) [overrides task.yaml]")
  private val diskAvailableMb by option(ArgType.Int, fullName = "disk-available-mb", description = "minimum agent free disk (MB) [overrides task.yaml]")
  private val gpu by option(ArgType.String, fullName = "gpu", description = "GPU requirement: 'true' forces GPU, 'false' forces CPU [overrides task.yaml]")
  private val gpuMemoryMb by option(ArgType.Int, fullName = "gpu-memory-mb", description = "minimum agent GPU VRAM (MB) [overrides task.yaml]")
  private val sandboxHeapMb by option(ArgType.Int, fullName = "sandbox-heap-mb", description = "minimum agent sandbox heap (MB) [overrides task.yaml]")
  private val os by option(ArgType.String, fullName = "os", description = "allowed agent OS values, comma-separated (any of) [overrides task.yaml]")
  private val arch by option(ArgType.String, fullName = "arch", description = "allowed agent architectures, comma-separated (any of) [overrides task.yaml]")
  private val gpuName by option(ArgType.String, fullName = "gpu-name", description = "allowed GPU model names, comma-separated (any of) [overrides task.yaml]")
  private val engineVersion by option(ArgType.String, fullName = "engine-version", description = "PyTorch agent-abi version range(s) e.g. 2.* or 2.0.0..3.0.0, comma-separated, or '*' to opt out of auto-pin [overrides task.yaml]")
  private val runtimeVersion by option(ArgType.String, fullName = "runtime-version", description = "IFED agent runtime version range [overrides task.yaml]")

  private val runId = UUID.randomUUID().toString().take(7)
  private val runDir by lazy { Path.of(taskDirPath, "runs", runId) }
  // null target == run the whole stack locally; every other value resolves to a remote.
  private val selectedServer by lazy { selectedServer(server) }
  private val target by lazy { if (selectedServer == SIMULATION) null else resolveServer(selectedServer) }
  private val storageOverride by lazy { parseStorageFromEnv() ?: target?.storage }
  // Grafana rides the same gateway as the server when the target uses one URL.
  private val grafanaUrl by lazy {
    target?.takeIf { it.driver == it.assigner }
      ?.let { "${it.driver}/grafana/d/ifed-overview" }
  }

  override fun execute() = runBlocking {
    val taskDir = Path.of(taskDirPath)
    require(TaskPlan.parseEngineType(taskDir) != ExecutionEngineType.PYTORCH) {
      "PyTorch tasks must now be run directly as Python scripts. " +
        "Run 'uv run python plan.py' from the task directory, using ifed.submit() or ifed.session()."
    }
    val isSimulation = target == null
    runDir.createDirectories()
    setLogDir(runDir)
    val tmpDir = taskDir.resolve(".build").also {
      deleteRecursivelyNoFollow(it)
      it.createDirectories()
    }
    val plan = makePlan(taskDir, tmpDir)
    val taskSpec = effectiveSpec(parseTaskSpec(taskDir))
    println("Logs: ${runDir.resolve("ifed.log")}")
    // Print upfront on its own line — not lazily, which would land mid "Uploading artifacts..." phase line.
    storageOverride?.let { println("${YELLOW}Artifact storage: $it${RESET}") }
    if (isSimulation && plan.simulationHint.isNotEmpty()) println("$YELLOW${plan.simulationHint}$RESET")
    TaskRunningScreen(plain = plain, grafanaUrl = grafanaUrl).use { screen ->
      val env = makeEnv(taskDir)
      val controller = TaskAbortController(screen)
      val shutdownHook = Thread {
        runCatching { screen.cancelUpdates() }
        runCatching { println("\nShutting down...") }
        runCatching { env.close() }
        ProcessHandle.current().descendants().forEach { it.destroyForcibly() }
      }
      Runtime.getRuntime().addShutdownHook(shutdownHook)
      try {
        val resumeId = resume
        if (resumeId != null) {
          screen.toolPhase("Compiling")
          plan.compile()
          env.start()
          controller.currentTaskId = resumeId
          screen.taskCreated(resumeId, taskUrl = null)
          requireManagedTask(env.driver, resumeId)
          val outDir = output ?: runDir.resolve("result").toString()
          waitForTask(resumeId, env.driver, outDir, storageOverride, screen, controller, plan)
        } else {
          // Validation reads plan.datasetFields() and plan.runtime(), which both probe the venv.
          screen.toolPhase("Preparing")
          plan.prepare(verbose = false)
          screen.toolPhase("Validating")
          env.start()
          // Artifacts do not exist yet and are not validated, so validation sees the task
          // that will be submitted with empty references in their place.
          env.driver.validateTask(buildTask(taskSpec, plan, UploadedArtifacts(EMPTY_REF, EMPTY_REF, null)))
          screen.toolPhase("Compiling")
          val planArtifacts = plan.compile(taskSpec.init)
          val task = makeTask(taskSpec, plan, planArtifacts, env, screen)
          runTask(env.driver, task, env.wait, plan, screen, controller)
        }
      } finally {
        controller.close()
        env.close()
        Runtime.getRuntime().removeShutdownHook(shutdownHook)
      }
    }
  }


  // A client-driven session has no iteration loop for the CLI to follow to completion.
  private suspend fun requireManagedTask(driver: DriverApi, taskId: String) {
    val progress = driver.getTaskStatus(taskId).progress ?: return
    if (progress.totalIterations > 0) return
    error(
      "Task $taskId is client-driven (iterationCount = 0); --resume cannot follow it. " +
        "Drive its iterations through POST /driver/v1/tasks/$taskId/iterations."
    )
  }

  private fun makeEnv(taskDir: Path): RunEnvironment {
    target?.let { return ExternalEnvironment(it.driver, !noWait) }
    require(resume == null) { "--resume needs a remote server; it cannot attach to a --server $SIMULATION run" }
    return SimulationEnvironment(
      taskDir.resolve("simulation.yaml"),
      runDir,
      !noCleanup,
      output,
    )
  }

  private fun makePlan(taskDir: Path, tmpDir: Path): TaskPlan {
    if (!taskDir.exists() || !taskDir.isDirectory()) {
      error("Directory '$taskDirPath' does not exist or is not a directory")
    }
    return TaskPlan.create(taskDir, TaskPlan.parseEngineType(taskDir), tmpDir, workspace)
  }

  private suspend fun runTask(driver: DriverApi, task: FederatedTask, wait: Boolean, plan: TaskPlan, screen: TaskRunningScreen, controller: TaskAbortController) {
    val status = driver.createTask(task)
    controller.currentTaskId = status.taskId
    screen.taskCreated(status.taskId, status.taskUrl, status.metricsUrl)
    if (wait) {
      val outDir = output ?: runDir.resolve("result").toString()
      waitForTask(status.taskId, driver, outDir, storageOverride, screen, controller, plan)
    }
  }

  // Applies CLI flags on top of the parsed task.yaml; a set flag wins, otherwise the file value stands.
  private fun effectiveSpec(spec: TaskSpec): TaskSpec = spec.copy(
    population = population ?: spec.population,
    cardinality = cardinality ?: spec.cardinality,
    version = taskVersion ?: spec.version,
    iterations = iterations ?: spec.iterations,
    init = input?.let { Path.of(it) } ?: spec.init,
    assignSeparation = assignSeparation?.let { TaskSpec.AssignSeparation(it.toLong()) } ?: spec.assignSeparation,
    cpuCount = cpuCount ?: spec.cpuCount,
    memoryMb = memoryMb ?: spec.memoryMb,
    diskAvailableMb = diskAvailableMb?.toLong() ?: spec.diskAvailableMb,
    gpu = gpu?.let { it.toBooleanStrictOrNull() ?: error("--gpu must be 'true' or 'false', got '$it'") } ?: spec.gpu,
    gpuMemoryMb = gpuMemoryMb?.toLong() ?: spec.gpuMemoryMb,
    sandboxHeapMb = sandboxHeapMb ?: spec.sandboxHeapMb,
    os = os?.csvOrNull() ?: spec.os,
    arch = arch?.csvOrNull() ?: spec.arch,
    gpuName = gpuName?.csvOrNull() ?: spec.gpuName,
    engineVersion = engineVersion?.csvOrNull() ?: spec.engineVersion,
    runtimeVersion = runtimeVersion ?: spec.runtimeVersion,
  )

  private suspend fun makeTask(
    taskSpec: TaskSpec,
    plan: TaskPlan,
    planArtifacts: PlanArtifacts,
    env: RunEnvironment,
    screen: TaskRunningScreen,
  ): FederatedTask {
    validateTaskSpec(taskSpec, plan, planArtifacts)
    val artifacts = uploadArtifacts(env.driver, planArtifacts, plan.filename, planArtifacts.initialState, screen)
    return buildTask(taskSpec, plan, artifacts)
  }

  private fun validateTaskSpec(taskSpec: TaskSpec, plan: TaskPlan, planArtifacts: PlanArtifacts) {
    require(taskSpec.iterations >= 1) {
      "iterations must be at least 1, got ${taskSpec.iterations}. Client-driven tasks (iterationCount = 0) " +
        "are created and stepped through the driver HTTP API (POST /driver/v1/tasks{,/{id}/iterations})."
    }
    require(plan.serverComputesInitialState || planArtifacts.initialState != null) {
      "${plan.sourceName} defines no init() function, and the ${plan.engine} server does not " +
        "compute one — init() is evaluated at compile time and submitted as the task's " +
        "sourceState. Add init() to the plan, or create the task through the driver HTTP API " +
        "with an explicit sourceState."
    }
  }

  private fun buildTask(
    taskSpec: TaskSpec,
    plan: TaskPlan,
    artifacts: UploadedArtifacts,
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

    return FederatedTask(
      population = Population(
        name = taskSpec.population,
        cardinality = taskSpec.cardinality,
        version = VersionRange.of(taskSpec.version ?: "*")
      ),
      computation = Computation(
        engine = ComputationEngine(type = plan.engine, runtime = plan.runtime()),
        workDir = "",
        serverPlan = artifacts.serverPlanRef,
        agentPlan = artifacts.agentPlanRef,
        sourceState = artifacts.stateRef,
        policy = ComputationPolicy(
          dataAvailability = dataAvailabilityPolicies,
          assignSeparation = AssignSeparationPolicy(taskSpec.assignSeparation?.iterationDelta ?: 0),
          require = makeRequirements(taskSpec, plan.engine),
        ),
      ),
      iterationCount = taskSpec.iterations.toLong(),
      metrics = defaultedMetrics(taskSpec.metrics, defaultProjectName()),
    )
  }

  // Plan/task name (task-dir basename) — the default trackio project when task.yaml omits one.
  private fun defaultProjectName(): String =
    sanitizeProject(Path.of(taskDirPath).toAbsolutePath().normalize().fileName?.toString().orEmpty())

  private fun makeRequirements(spec: TaskSpec, engine: ExecutionEngineType): Requirements {
    spec.runtimeVersion?.let { VersionRange.of(it) } // fail-fast on a malformed range
    val runtimeVersion = spec.runtimeVersion ?: autoPinRuntimeVersion()
    val explicit = spec.engineVersion
    val engineVersion = when {
      explicit == null -> autoPinEngineVersion(engine)
      engine != ExecutionEngineType.PYTORCH ->
        error("engineVersion is only valid for PyTorch plans (plan engine is $engine)")
      else -> explicit
    }
    // Ranges are the wire format, so a wildcard is a declaration ("any") rather than an
    // opt-out; fail here on a malformed one instead of at submit.
    engineVersion?.forEach { VersionRange.of(it) }
    return Requirements(
      cpuCount = spec.cpuCount,
      memoryMb = spec.memoryMb,
      diskAvailableMb = spec.diskAvailableMb,
      gpu = spec.gpu,
      gpuMemoryMb = spec.gpuMemoryMb,
      sandboxHeapMb = spec.sandboxHeapMb,
      runtimeVersion = runtimeVersion,
      os = spec.os,
      arch = spec.arch,
      gpuName = spec.gpuName,
      engineVersion = engineVersion,
    )
  }

  private fun autoPinEngineVersion(engine: ExecutionEngineType): List<String>? {
    if (engine != ExecutionEngineType.PYTORCH) return null
    val abi = toolAgentAbiVersion()
    if (abi == null) {
      log.warn("No bundled agent-abi-version.txt found; skipping engineVersion auto-pin")
      return null
    }
    // Major is the compatibility axis, so pin the whole major: a patch or minor release of
    // ifed-agent-abi must not strand a fleet that can still run this plan.
    return listOf("${abi.substringBefore('.')}.*")
  }

  // The CLI ships from the same tree as the agent, so its own agent build version is the
  // runtime this plan expects; major is the compatibility axis, as with the engine ABI.
  private fun autoPinRuntimeVersion(): String? {
    val agent = resourceOrNull(javaClass.classLoader, "agent-version.txt")
    if (agent == null) {
      log.warn("No bundled agent-version.txt found; skipping runtimeVersion auto-pin")
      return null
    }
    return "${agent.substringBefore('.')}.*"
  }

  private fun toolAgentAbiVersion(): String? =
    resourceOrNull(javaClass.classLoader, "agent-abi-version.txt")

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

    screen.toolPhase("Uploading artifacts")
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

// project defaults here (not the driver) to the plan/task name so runs of the same plan group
// together in trackio; backend is required in the metrics block.
internal fun defaultedMetrics(metrics: MetricsConfig?, defaultProject: String): MetricsSpec? =
  metrics?.let { MetricsSpec(backend = it.backend, project = it.project ?: defaultProject) }

// Coerce a derived project name to the meter allowlist (^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$):
// unsupported chars → '.', drop a leading '.'/'-'/'_' (must start alnum), cap length.
internal fun sanitizeProject(raw: String): String =
  raw.replace(Regex("[^A-Za-z0-9._-]"), ".").trimStart('.', '-', '_').take(128).ifBlank { "ifed" }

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
