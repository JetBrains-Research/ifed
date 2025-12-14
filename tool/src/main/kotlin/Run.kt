package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.agent.hive.AgentAppConfig
import org.jetbrains.ifed.agent.hive.AgentConfig
import org.jetbrains.ifed.agent.hive.AgentDatasetConfig
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files

@OptIn(ExperimentalCli::class)
class Run : Subcommand("run", "Run federated compute task with optional simulation") {
  companion object {
    val log: Logger = LoggerFactory.getLogger(Run::class.java)
  }

  private val taskDir by argument(
    ArgType.String,
    fullName = "task-dir",
    description = "Directory containing Kotlin files"
  )

  private val simulate by option(
    ArgType.Boolean,
    fullName = "simulate",
    description = "Run in simulation mode"
  )

  private val yamlMapper: ObjectMapper = ObjectMapper(YAMLFactory())
    .registerKotlinModule()

  override fun execute() {
    val dir = File(taskDir)
    if (!dir.exists() || !dir.isDirectory) {
      error("Directory '$taskDir' does not exist or is not a directory")
    }

    if (simulate == true) {
      executeSimulation(dir)
    } else {
      error("Non-simulation mode is not yet implemented. Please use --simulate flag.")
    }
  }

  private fun executeSimulation(dir: File) {
    log.info("Running in simulation mode for task directory: ${dir.absolutePath}")

    // Read and compile Kotlin files
    val ktFiles =
      dir.listFiles { file -> file.extension == "kt" } ?: error("Cannot read directory '${dir.absolutePath}'")

    if (ktFiles.isEmpty()) {
      error("No .kt files found in directory '${dir.absolutePath}'")
    }

    val sourceCode = ktFiles.joinToString("\n\n") { file ->
      file.readText()
    }

    val tempDir = File.createTempFile("ifed-run-", "").apply {
      delete()
      mkdirs()
    }

    try {
      // Compile the plan
      log.info("Compiling plan...")
      val jarBytes = compile(sourceCode, tempDir, "Plan.kt")
      val jarFile = tempDir.resolve("plan.jar")
      jarFile.writeBytes(jarBytes.toByteArray())

      // Load compiled class and execute simulate()
      log.info("Executing simulate() function...")
      val classLoader = URLClassLoader(arrayOf(jarFile.toURI().toURL()), this::class.java.classLoader)
      val planKt = classLoader.loadClass("PlanKt")
      val simulateMethod = planKt.getDeclaredMethod("simulate")
      val agentsSequence = simulateMethod.invoke(null) as? Sequence<*>
        ?: error("simulate() did not return a Sequence")

      // Create temporary directory for agent configs
      val agentConfigDir = Files.createTempDirectory("ifed-agents-").also {
        log.info("Created agent config directory: $it")
      }

      // Convert agents to YAML configs
      val agentConfigs = mutableListOf<AgentConfig>()
      agentsSequence.forEachIndexed { index, agent ->
        val agentConfig = convertToAgentConfig(agent!!, classLoader)
        agentConfigs.add(agentConfig)

        // Write agent config to YAML file
        val agentFile = agentConfigDir.resolve("agent-${index + 1}.yaml")
        yamlMapper.writeValue(agentFile.toFile(), agentConfig)
        log.info("Created agent config: $agentFile")
      }

      log.info("Created ${agentConfigs.size} agent configurations")

      // Create and run simulator
      log.info("Starting simulator...")
      val simulatorTmpDir = Files.createTempDirectory("ifed-simulator-")
      val simulator = Simulator(simulatorTmpDir, agentConfigs)

      runBlocking {
        simulator.use {
          it.start()
          log.info("Simulator is running. Press Ctrl+C to stop.")
          // Keep the simulator running
          // In a real scenario, we'd wait for task completion
          Thread.sleep(Long.MAX_VALUE)
        }
      }

    } catch (e: Exception) {
      log.error("Error during simulation:", e)
      throw e
    } finally {
      tempDir.deleteRecursively()
    }
  }

  private fun convertToAgentConfig(agent: Any, classLoader: ClassLoader): AgentConfig {
    val agentClass = classLoader.loadClass("Agent")
    val populationField = agentClass.getDeclaredField("population").apply { isAccessible = true }
    val appsField = agentClass.getDeclaredField("apps").apply { isAccessible = true }
    val population = populationField.get(agent) as String
    val appsMap = appsField.get(agent) as Map<*, *>
    val appConfigs = appsMap.entries.map { (appName, datasetsMap) ->
      val datasetConfigs = (datasetsMap as Map<*, *>).entries.map { (datasetName, dataSequence) ->
        val dataList = (dataSequence as Sequence<*>).map { record ->
          val recordClass = record!!::class.java
          val fields = recordClass.declaredFields
          fields.associate { field ->
            field.isAccessible = true
            field.name to field.get(record)
          }
        }.toList()

        AgentDatasetConfig(
          name = datasetName as String,
          data = dataList
        )
      }

      AgentAppConfig(
        name = appName as String,
        datasets = datasetConfigs
      )
    }

    return AgentConfig(
      version = "1.0.0",
      population = population,
      apps = appConfigs
    )
  }
}
