package org.jetbrains.ifed.tool

import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.absolute

class KotlinPlan(private val taskDir: Path) : TaskPlan {
  override fun serialize(): ByteString {
    val path = taskDir.absolute()
    val sources =
      taskDir.toFile().listFiles { file -> file.extension == "kt" } ?: error("Cannot read directory '$path'")
    if (sources.isEmpty()) error("No .kt files found in directory '$path'")
    val sourceCode = sources.joinToString("\n\n") { it.readText() }
    val buildDir = Files.createTempDirectory("ifed-run-").also { it.toFile().mkdirs() }
    try {
      return compile(sourceCode, buildDir.toFile(), "Plan.kt")
    } finally {
      buildDir.toFile().deleteRecursively()
    }
  }

  override fun template(): Path {
    val planKt = taskDir.resolve("Plan.kt")
    val planKtTemplate = resource(this, "templates/Plan.kt")
    planKt.toFile().writeText(planKtTemplate)
    return planKt
  }

  override val engine = ExecutionEngineType.KOTLIN
}
