package org.jetbrains.ifed.tool

import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.kotlin.common.ParsedPlan
import java.nio.file.Path
import kotlin.io.path.absolute

class KotlinTaskPlan(private val taskDir: Path, private val tmpDir: Path) : TaskPlan {

  private val parsed by lazy { ParsedPlan(compileJar()) }

  override val engine = ExecutionEngineType.KOTLIN
  override val filename = "plan.jar"

  private fun compileJar(): Path {
    val path = taskDir.absolute()
    val gradleSourceDir = taskDir.resolve("src/main/kotlin").toFile()
    val sourceDir = if (gradleSourceDir.isDirectory) gradleSourceDir else taskDir.toFile()
    val sources = sourceDir
      .listFiles { file -> file.extension == "kt" }
      ?: error("Cannot read directory '$path'")
    if (sources.isEmpty()) error("No .kt files found in directory '$path'")
    val sourceCode = sources.joinToString("\n\n") { it.readText() }
    return compile(sourceCode, tmpDir.toFile(), "Plan.kt")
  }

  override fun serialize(): PlanArtifacts {
    val jar = compileJar()
    return PlanArtifacts(jar, jar)
  }

  override fun template(): Path {
    val kotlinDir = taskDir.resolve("src/main/kotlin")
    kotlinDir.toFile().mkdirs()
    val planKt = kotlinDir.resolve("Plan.kt")
    val planKtTemplate = resource(this, "templates/kotlin/Plan.kt")
    planKt.toFile().writeText(planKtTemplate)
    return planKt
  }

  override fun view(stateFile: Path) = parsed.serverState(stateFile.toFile().readBytes())
  override fun datasetFields() = parsed.getDatasetFields()
  override fun prepareInitState(statePath: Path) = statePath
  override suspend fun test() {
    parsed.test()
  }

  override val simulationHint = "To debug trace: write 'println(\"#<your message>\")' in any place in Plan.kt"
}
