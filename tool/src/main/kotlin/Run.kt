package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.driver.api.http.*
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.Version
import org.jetbrains.ifed.population.VersionRange
import org.jetbrains.ifed.tool.Run.Companion.log
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

interface RunEnvironment : AutoCloseable {
  val driver: DriverApi
  val storage: ArtifactStorageSpec
  val wait: Boolean
}

// todo: remove plan, parse yaml
class SimulationEnvironment(plan: PlanTraits) : RunEnvironment {
  private val workDir = Files.createTempDirectory("ifed-simulator-")
  private val yamlMapper: ObjectMapper = ObjectMapper(YAMLFactory())
    .registerKotlinModule()

  override val driver: Simulator
  override val storage: ArtifactStorageSpec = ArtifactStorageSpec.Fs(workDir)
  override val wait: Boolean = true

  init {
    try {
      val agentConfigs = plan.makeAgentSimulationConfig()
      val agentConfigDir = workDir.resolve("agents").also { it.toFile().mkdirs() }
      // todo: make a single config and general, not in traits
      agentConfigs.forEachIndexed { index, agentConfig ->
        val agentSpec = agentConfigDir.resolve("agent-${index + 1}.yaml")
        yamlMapper.writeValue(agentSpec.toFile(), agentConfig)
      }

      driver = Simulator(workDir, agentConfigs)
    } catch (e: Exception) {
      log.error("Error during simulation:", e)
      throw e
    }
  }

  override fun close() {
    driver.close()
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

  private val output by option(
    ArgType.String,
    fullName = "out",
    description = "path to result file"
  )

  private val simulate by option(
    ArgType.Boolean,
    fullName = "simulate",
    description = "Run in simulation mode"
  )

  private val yamlMapper: ObjectMapper = ObjectMapper(YAMLFactory())
    .registerKotlinModule()

  override fun execute() = runBlocking {
    val taskDir = Path.of(taskDirPath)
    val planTraits = makePlanTraits(taskDir)
    val taskSpec = parseTaskSpec(taskDir)
    makeEnv(planTraits).use {
      val task = makeTask(taskSpec, planTraits, it.storage)
      runTask(it.driver, task, wait = it.wait)
    }
  }

  private fun parseTaskSpec(taskDir: Path) =
    yamlMapper.readValue(taskDir.resolve("task.yaml").toFile(), TaskSpec::class.java)

  private fun makeEnv(plan: PlanTraits): RunEnvironment {
    // todo: support gcs
    if (simulate != true) {
      error("Non-simulation mode is not yet implemented. Please use --simulate flag.")
    }

    return SimulationEnvironment(plan)
  }

  private fun makePlanTraits(dirPath: Path): PlanTraits {
    val dir = dirPath.toFile()
    if (!dir.exists() || !dir.isDirectory) {
      error("Directory '$taskDirPath' does not exist or is not a directory")
    }

    val typeFile = File(dir, "type")
    if (!typeFile.exists()) {
      error("File 'type' not found in directory '$taskDirPath'")
    }

    val taskType = ExecutionEngineType.valueOf(typeFile.readText().trim())
    val factory = PlanTraitsFactory.create(taskType)
    return factory.createTraits(dir)
  }

  private suspend fun runTask(driver: DriverApi, task: FederatedTask, wait: Boolean) {
    var status = driver.createTask(task)
    if (!wait) {
      log.info("Task created: ${status.taskId}")
      return
    }

    while (!status.isFinished()) {
      status = driver.getTaskStatus(status.taskId)
      delay(1000)
    }

    if (status.error != null) {
      throw RuntimeException("Task failed: ${status.error}")
    }

    log.info("Task completed successfully")
    if (output != null) {
      val storage = createArtifactStorage(status.result!!.storage)
      storage.download(status.result!!.targetState, Path.of(output))
      log.info("Result written to $output")
    }
  }

  private suspend fun makeTask(
    taskSpec: TaskSpec,
    plan: PlanTraits,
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
        engine = ComputationEngine(type = plan.engineType),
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
