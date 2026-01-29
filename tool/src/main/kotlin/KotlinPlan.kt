package org.jetbrains.ifed.tool

import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.kotlin.ParsedPlan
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

    val jarBytes = compile(sourceCode, targetDir.toFile(), "Plan.kt")
    val jarFile = targetDir.resolve("plan.jar")
    jarFile.toFile().writeBytes(jarBytes.toByteArray())
    return jarFile
  }

  override fun serialize(): ByteString {
    val tempDir = Files.createTempDirectory("ifed-serialize-")
    try {
      val jarFile = compileToJarFile(tempDir)
      return ByteString(jarFile.toFile().readBytes())
    } finally {
      tempDir.toFile().deleteRecursively()
    }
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
    val jarBytes = serialize()
    val plan = ParsedPlan(jarBytes)
    val stateBytes = stateFile.toFile().readBytes()
    return plan.serverState(stateBytes)
  }
}
