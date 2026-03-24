package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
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

  private val yamlMapper = ObjectMapper(YAMLFactory()).registerKotlinModule()
  private val jsonMapper = ObjectMapper().registerKotlinModule()

  private val taskSpec by lazy {
    val taskYaml = taskDir.resolve("task.yaml")
    if (taskYaml.toFile().exists()) yamlMapper.readValue(taskYaml.toFile(), TaskSpec::class.java) else null
  }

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
    val builderSpecs = taskSpec?.datasets?.filter { it.builder != null } ?: emptyList()
    if (builderSpecs.isEmpty()) return PlanArtifacts(jar, jar)

    // Embed builders.json into the JAR
    val buildersJson = builderSpecs.associate { ds ->
      val key = ds.alias ?: ds.name
      key to mapOf(
        "function_name" to ds.builder,
        "base_dataset" to ds.base?.name,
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
    return PlanArtifacts(enrichedJar, enrichedJar)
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

  override fun datasetFields(): Map<String, Map<String, String>> {
    val inferredFields = parsed.getDatasetFields()
    val datasets = taskSpec?.datasets ?: return inferredFields
    // If there are builders, adjust: omit generators, remap base-backed to base name
    val hasBuilders = datasets.any { it.builder != null }
    if (!hasBuilders) return inferredFields
    return buildMap {
      for (ds in datasets) {
        if (ds.builder != null && ds.base == null) continue // generator — omit
        val fieldKey = ds.alias ?: ds.name
        if (ds.base != null) {
          // Use base schema if provided, otherwise fall back to inferred fields
          val fields = ds.base.schema ?: inferredFields[fieldKey] ?: emptyMap()
          put(ds.base.name, fields)
        } else {
          val fields = inferredFields[fieldKey] ?: inferredFields[ds.name] ?: emptyMap()
          put(ds.name, fields)
        }
      }
    }
  }

  override fun prepareInitState(statePath: Path) = statePath
  override suspend fun test() {
    parsed.test()
  }

  override val simulationHint = "To debug trace: write 'println(\"#<your message>\")' in any place in Plan.kt"
}
