package org.jetbrains.ifed.tool

import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.kotlin.ParsedPlan
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.absolute

class KotlinPlan(private val taskDir: Path) : TaskPlan {

  private fun compileToJarFile(targetDir: Path): Path {
    val path = taskDir.absolute()
    val sources =
      taskDir.toFile().listFiles { file -> file.extension == "kt" } ?: error("Cannot read directory '$path'")
    if (sources.isEmpty()) error("No .kt files found in directory '$path'")
    val sourceCode = sources.joinToString("\n\n") { it.readText() }

    val jarFile = targetDir.resolve("plan.jar")
    compile(sourceCode, targetDir.toFile(), "Plan.kt").use { jarStream ->
      jarFile.toFile().writeBytes(jarStream.readBytes())
    }
    return jarFile
  }

  override fun serialize(): InputStream {
    val tempDir = Files.createTempDirectory("ifed-serialize-")
    val jarFile = compileToJarFile(tempDir)
    val bytes = jarFile.toFile().readBytes()
    tempDir.toFile().deleteRecursively()
    return bytes.inputStream()
  }

  override fun template(): Path {
    val planKt = taskDir.resolve("Plan.kt")
    val planKtTemplate = resource(this, "templates/Plan.kt")
    planKt.toFile().writeText(planKtTemplate)
    return planKt
  }

  override val engine = ExecutionEngineType.KOTLIN
  override val filename = "plan.jar"

  override fun view(stateFile: Path): String {
    val plan = serialize().use { ParsedPlan(it) }
    val stateBytes = stateFile.toFile().readBytes()
    return plan.serverState(stateBytes)
  }
}
