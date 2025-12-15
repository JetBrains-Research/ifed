package org.jetbrains.ifed.tool

import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.agent.hive.AgentConfig
import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeBytes

class KotlinTaskFactory : PlanTraitsFactory {
  @OptIn(ExperimentalPathApi::class)
  override fun createTraits(taskDir: File): PlanTraits {
    val path = taskDir.absolutePath
    val sources = taskDir.listFiles { file -> file.extension == "kt" } ?: error("Cannot read directory '$path'")
    if (sources.isEmpty()) error("No .kt files found in directory '$path'")
    val sourceCode = sources.joinToString("\n\n") { it.readText() }
    val tempDir = Files.createTempDirectory("ifed-run-")
    try {
      val jarBytes = compile(sourceCode, tempDir.toFile(), "Plan.kt")
      return KotlinTask(jarBytes)
    } finally {
      tempDir.deleteRecursively()
    }
  }

  override fun createPlanTemplate(taskDir: File): Path {
    val planKt = File(taskDir, "Plan.kt")
    val planKtTemplate = resource(this, "templates/Plan.kt")
    planKt.writeText(planKtTemplate)
    return Path.of(planKt.path)
  }
}

class KotlinTask(private val bytes: ByteString) : PlanTraits {
  override fun serialize(): ByteString = bytes

  override fun makeAgentSimulationConfig(): List<AgentConfig> {
    val tempDir = Files.createTempDirectory("ifed-run-")
    try {
      val jarFile = tempDir.resolve("plan.jar")
      jarFile.writeBytes(bytes.toByteArray())
      val classLoader = URLClassLoader(arrayOf(jarFile.toUri().toURL()), this::class.java.classLoader)
      val planKt = classLoader.loadClass("PlanKt")
      val simulateMethod = planKt.getDeclaredMethod("simulate")
      val result = simulateMethod.invoke(null) as? Sequence<*> ?: error("simulate() did not return a Sequence")
      return result.map { agentObj -> convertToConfig(agentObj!!) }.toList()
    } finally {
      tempDir.toFile().deleteRecursively()
    }
  }

  override val engineType = ExecutionEngineType.KOTLIN

  private fun convertToConfig(agentObj: Any): AgentConfig {
    val agentClass = agentObj::class.java
    val versionField = agentClass.getDeclaredField("version").apply { isAccessible = true }
    val populationField = agentClass.getDeclaredField("population").apply { isAccessible = true }
    val datasetsField = agentClass.getDeclaredField("datasets").apply { isAccessible = true }
    val version = versionField.get(agentObj) as String
    val population = populationField.get(agentObj) as String

    @Suppress("UNCHECKED_CAST")
    val datasets = datasetsField.get(agentObj) as Map<String, Sequence<Any>>

    return AgentConfig(version, population, datasets)
  }
}
