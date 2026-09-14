package org.jetbrains.ifed.tool

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.common.serialize.jsonMapper
import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.kotlin.common.ParsedPlan
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.absolute

class KotlinTaskPlan(private val taskDir: Path, private val tmpDir: Path) : TaskPlan {

  private val parsed by lazy { ParsedPlan(compileJar()) }

  override val engine = ExecutionEngineType.KOTLIN
  override val filename = "plan.jar"
  override val sourceName = "Plan.kt"
  override val serverComputesInitialState = true

  private val jsonMapper = jsonMapper()

  private val taskSpec by lazy { parseTaskSpec(taskDir) }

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

  override suspend fun prepare(verbose: Boolean) {}
  // The Kotlin plan format is unversioned, so there is nothing to declare.
  override fun runtime() = emptyMap<String, String>()

  override suspend fun compile(inputDir: Path?): PlanArtifacts = withContext(Dispatchers.IO) {
    val jar = compileJar()
    val discovered = parsed.discoverBuilders()
    if (discovered.isEmpty()) return@withContext PlanArtifacts(jar, jar)

    val buildersJson = discovered.entries.associate { (dsName, builder) ->
      dsName to mapOf(
        "function_name" to dsName,
        "base_dataset" to builder.baseDatasetName,
      )
    }

    val enrichedJar = tmpDir.resolve("plan-with-builders.jar")
    ZipFile(jar.toFile()).use { original ->
      ZipOutputStream(enrichedJar.toFile().outputStream()).use { out ->
        for (entry in original.entries()) {
          out.putNextEntry(ZipEntry(entry.name))
          original.getInputStream(entry).use { it.copyTo(out) }
          out.closeEntry()
        }
        out.putNextEntry(ZipEntry("builders.json"))
        out.write(jsonMapper.writeValueAsBytes(buildersJson))
        out.closeEntry()
      }
    }
    return@withContext PlanArtifacts(enrichedJar, enrichedJar)
  }

  override fun template(): Path {
    val kotlinDir = taskDir.resolve("src/main/kotlin")
    kotlinDir.toFile().mkdirs()
    val planKt = kotlinDir.resolve("Plan.kt")
    val planKtTemplate = resource(this, "templates/kotlin/Plan.kt")
    planKt.toFile().writeText(planKtTemplate)
    return planKt
  }

  // Kotlin tasks have no user export hook yet — the raw result blob is left as-is.
  override suspend fun export(stateFile: Path, outDir: Path) {}

  override fun datasetFields(): Map<String, Map<String, String>> {
    val inferredFields = parsed.getDatasetFields()
    val builders = parsed.discoverBuilders()
    val datasets = taskSpec.datasets

    return buildMap {
      for ((dsName, fields) in inferredFields) {
        val builder = builders[dsName]
        val dsSpec = datasets?.find { it.name == dsName || it.alias == dsName }

        if (builder != null) {
          when (builder.kind) {
            ParsedPlan.BuilderKind.GENERATOR -> continue
            ParsedPlan.BuilderKind.CONVERTER -> {
              val baseName = builder.baseDatasetName ?: dsName
              put(baseName, builder.baseSchema)
            }
          }
        } else {
          val name = dsSpec?.name?.ifEmpty { null } ?: dsName
          put(name, fields)
        }
      }
    }
  }

  override suspend fun test() {
    parsed.test()
  }

  override val simulationHint = "Hint: 'println(\"your message\")' in Plan.kt for tracing"
}
