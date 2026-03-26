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
    if (!taskYaml.toFile().exists()) return@lazy TaskSpec()
    if (isAllComments(taskYaml)) return@lazy TaskSpec()
    yamlMapper.readValue(taskYaml.toFile(), TaskSpec::class.java) ?: TaskSpec()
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
    val discovered = parsed.discoverBuilders()
    val explicitBuilders = taskSpec?.datasets?.filter { it.builder != null } ?: emptyList()

    if (discovered.isEmpty() && explicitBuilders.isEmpty()) return PlanArtifacts(jar, jar)

    val resolved = resolveBuilders(discovered)
    val buildersJson = resolved.entries.associate { (paramName, builder) ->
      paramName to mapOf(
        "function_name" to builder.jvmMethodName,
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
    val resolved = resolveBuilders(parsed.discoverBuilders())
    val datasets = taskSpec?.datasets

    return buildMap {
      for ((paramName, fields) in inferredFields) {
        val builder = resolved[paramName]
        val dsSpec = datasets?.find { (it.alias ?: it.name) == paramName }

        if (builder != null) {
          when (builder.kind) {
            ParsedPlan.BuilderKind.GENERATOR -> continue
            ParsedPlan.BuilderKind.CONVERTER -> {
              val baseName = dsSpec?.base?.name?.ifEmpty { null }
                ?: builder.baseDatasetName
                ?: paramName
              put(baseName, builder.baseSchema)
            }
          }
        } else {
          // Physical dataset
          val name = dsSpec?.name?.ifEmpty { null } ?: paramName
          put(name, fields)
        }
      }
    }
  }

  override fun prepareInitState(statePath: Path) = statePath
  override suspend fun test() {
    parsed.test()
  }

  override val simulationHint = "To debug trace: write 'println(\"#<your message>\")' in any place in Plan.kt"

  /**
   * Merge auto-discovered builders with explicit task.yaml overrides.
   * task.yaml values override inferred ones; contradictions are errors.
   */
  private fun resolveBuilders(
    discovered: Map<String, ParsedPlan.DiscoveredBuilder>,
  ): Map<String, ParsedPlan.DiscoveredBuilder> {
    val datasets = taskSpec?.datasets ?: return discovered
    val result = discovered.toMutableMap()

    for (ds in datasets) {
      if (ds.builder == null) continue
      val paramName = ds.alias ?: ds.name
      val disc = discovered[paramName]

      if (disc != null) {
        // Merge: task.yaml base.name overrides inferred
        val baseName = ds.base?.name?.ifEmpty { null } ?: disc.baseDatasetName
        result[paramName] = disc.copy(baseDatasetName = baseName)
      } else {
        // Explicit builder not auto-discovered — resolve via getFunction
        val fn = parsed.getFunction(ds.builder!!)
        val jvmName = ds.builder!! // getFunction found it, so the name works
        val isGenerator = ds.base == null
        if (isGenerator) {
          result[paramName] = ParsedPlan.DiscoveredBuilder(
            jvmName, ParsedPlan.BuilderKind.GENERATOR, null, emptyMap(),
          )
        } else {
          result[paramName] = ParsedPlan.DiscoveredBuilder(
            jvmName, ParsedPlan.BuilderKind.CONVERTER,
            ds.base?.name?.ifEmpty { null },
            emptyMap(),
          )
        }
      }
    }
    return result
  }
}
