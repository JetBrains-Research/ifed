package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files

@OptIn(ExperimentalCli::class)
class Run : Subcommand("run", "Run federated compute task with optional simulation") {
  companion object {
    val log: Logger = LoggerFactory.getLogger(Run::class.java)
  }

  private val taskDir by argument(
    ArgType.String,
    fullName = "task-dir",
    description = "Directory containing Kotlin files",
  )

  private val simulate by option(
    ArgType.Boolean,
    fullName = "simulate",
    description = "Run in simulation mode"
  )

  private val yamlMapper: ObjectMapper = ObjectMapper(YAMLFactory())
    .registerKotlinModule()

  override fun execute() = runBlocking {
    val dir = File(taskDir)
    if (!dir.exists() || !dir.isDirectory) {
      error("Directory '$taskDir' does not exist or is not a directory")
    }

    val typeFile = File(dir, "type")
    if (!typeFile.exists()) {
      error("File 'type' not found in directory '$taskDir'")
    }
    val taskType = ExecutionEngineType.valueOf(typeFile.readText().trim())
    val factory = TaskFactory.create(taskType)
    val task = factory.createTask(dir)
    if (simulate == true) {
      simulate(dir, task)
    } else {
      error("Non-simulation mode is not yet implemented. Please use --simulate flag.")
    }
  }

  private suspend fun simulate(dir: File, task: Task) {
    log.info("Running in simulation mode for task from ${dir.absolutePath}")
    try {
      val agentConfigs = task.simulateAgents()
      val agentConfigDir = withContext(Dispatchers.IO) { Files.createTempDirectory("ifed-agents-") }
      agentConfigs.forEachIndexed { index, agentConfig ->
        val agentFile = agentConfigDir.resolve("agent-${index + 1}.yaml")
        yamlMapper.writeValue(agentFile.toFile(), agentConfig)
      }

      log.info("Agents created: ${agentConfigs.size}")
      log.info("Starting simulator...")
      val simulatorTmpDir = withContext(Dispatchers.IO) { Files.createTempDirectory("ifed-simulator-") }
      val simulator = Simulator(simulatorTmpDir, agentConfigs)
      simulator.use {
        it.start()
        it.createTask() // todo: implement
      }

    } catch (e: Exception) {
      log.error("Error during simulation:", e)
      throw e
    }
  }
}
