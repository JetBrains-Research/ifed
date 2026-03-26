package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.common.safetensors.SafetensorsInspector
import org.jetbrains.ifed.common.std.Platform
import org.jetbrains.ifed.common.std.TarGz
import org.jetbrains.ifed.common.std.Zip
import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.pytorch.common.PytorchAgentPlanBundle
import org.jetbrains.ifed.engine.pytorch.common.PytorchCompiler
import org.jetbrains.ifed.engine.pytorch.common.PytorchPaths
import org.jetbrains.ifed.engine.pytorch.common.PytorchServerPlanBundle
import org.jetbrains.ifed.engine.pytorch.common.StateZip
import org.slf4j.LoggerFactory
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText

class PytorchTaskPlan(private val taskDir: Path, private val tmpDir: Path) : TaskPlan {
  companion object {
    private val log = LoggerFactory.getLogger(PytorchTaskPlan::class.java)
    private val IFED_PYTORCH_HOME: Path
      get() = PytorchPaths.IFED_PYTORCH_HOME ?: error("IFED_PYTORCH_HOME is not set (user.home not available)")
    private val VENV_DIR: Path
      get() = PytorchPaths.VENV_DIR ?: PytorchPaths.IFED_PYTORCH_HOME?.resolve("venv")
        ?: error("PyTorch venv not configured")
    private val NATIVE_LIBS_DIR: Path
      get() = IFED_PYTORCH_HOME.resolve("native-libs")
    private val REQUIRED_PACKAGES = listOf("torch>=2.0", "safetensors>=0.4", "pyyaml>=6.0", "packaging", "numpy")
    private val DEPS_BASE_URL = System.getenv("IFED_DEPS_BASE_URL")
      ?: "https://packages.jetbrains.team/files/p/fed/fedor/ifed"
    private val yamlMapper = ObjectMapper(YAMLFactory()).registerKotlinModule()
  }

  override val engine = ExecutionEngineType.PYTORCH
  override val filename = "plan.pt"
  override val simulationHint = ""

  private val spec by lazy {
    val taskYaml = taskDir.resolve("task.yaml")
    require(taskYaml.exists()) { "task.yaml not found in $taskDir" }
    yamlMapper.readValue(taskYaml.toFile(), TaskSpec::class.java)
  }

  override fun serialize(): PlanArtifacts {
    val planPy = taskDir.resolve("plan.py")
    require(planPy.toFile().exists()) { "plan.py not found in $taskDir" }

    ensurePythonVenv()
    val serverPlanOutput = tmpDir.resolve("server_plan.pt")
    val agentPlanOutput = tmpDir.resolve("agent_plan.pt")
    val configJson = buildFederateConfigJson()

    val builderSpecs = spec.datasets?.filter { it.builder != null } ?: emptyList()
    val result = PytorchCompiler.compile(
      VENV_DIR, planPy, tmpDir,
      builders = builderSpecs.associate { (it.alias ?: it.name) to it.builder!! },
    )
    val fullConfig = configJson.toMutableMap()
    fullConfig["model_class"] = result.modelClass

    val builderPts = result.builderPts
    PytorchServerPlanBundle(planPy).save(serverPlanOutput)
    PytorchAgentPlanBundle(result.modelPt, fullConfig, builderPts).save(agentPlanOutput)

    return PlanArtifacts(serverPlanOutput, agentPlanOutput)
  }

  override fun template(): Path {
    ensurePythonVenv()
    ensureNativeLibs()
    println("Python venv: $VENV_DIR")
    for (filename in listOf("plan.py", "pyproject.toml", "README.md")) {
      val file = taskDir.resolve(filename)
      val content = resource(this, "templates/pytorch/$filename")
      file.toFile().writeText(content)
    }
    installIfedModule()
    return taskDir.resolve("plan.py")
  }

  override fun view(stateFile: Path): String {
    StateZip.unzipState(stateFile.toString()).use { stateDir ->
      val tensorsFile = Path.of(stateDir.path, "tensors.safetensors")
      require(tensorsFile.exists()) { "State ZIP does not contain tensors.safetensors" }

      val stats = SafetensorsInspector.readStats(tensorsFile)

      val metadataFile = Path.of(stateDir.path, "metadata.json")
      val metadata: Map<String, Any?>? = if (metadataFile.exists()) {
        val mapper = ObjectMapper()
        @Suppress("UNCHECKED_CAST")
        mapper.readValue(metadataFile.toFile(), Map::class.java) as Map<String, Any?>
      } else null

      return SafetensorsInspector.formatStats(stats, metadata)
    }
  }

  override fun prepareInitState(statePath: Path): Path {
    if (Zip.isZip(statePath)) return statePath

    // Wrap a raw safetensors file into a ZIP with tensors.safetensors + metadata.json
    val zipPath = tmpDir.resolve("init_state.zip")
    Zip.create(zipPath) {
      entry("tensors.safetensors", statePath)
      entry("metadata.json", "{}".toByteArray())
    }
    log.debug("Wrapped safetensors file into ZIP: {}", zipPath)
    return zipPath
  }

  override fun datasetFields(): Map<String, Map<String, String>> {
    val datasets = spec.datasets ?: return emptyMap()
    val targetField = spec.target
    return buildMap {
      for (dsSpec in datasets) {
        if (dsSpec.builder != null && dsSpec.base == null) {
          continue
        }
        val fieldKey = if (dsSpec.base != null) {
          dsSpec.base.name.ifEmpty { dsSpec.name }
        } else dsSpec.name
        if (fieldKey.isEmpty()) continue // builder without explicit name — no policy needed
        val schema = if (dsSpec.base != null) dsSpec.base.schema ?: dsSpec.schema else dsSpec.schema
        put(fieldKey, buildMap {
          schema.forEach { (name, type) ->
            if (name != targetField) put(name, type)
          }
        })
      }
    }
  }

  override suspend fun test() = withContext(Dispatchers.IO) {
    val python = ensurePythonVenv()
    ensureNativeLibs()
    installIfedModule()
    val planPy = taskDir.resolve("plan.py")
    val process = ProcessBuilder(python, planPy.toString())
      .inheritIO()
      .apply { environment()["PYTHONPATH"] = taskDir.toAbsolutePath().toString() }
      .start()

    val exitCode = process.waitFor()
    if (exitCode != 0) error("test() failed with exit code $exitCode")
  }

  private fun installIfedModule() {
    val python = VENV_DIR.resolve("bin/python").toString()
    val sitePackages = ProcessBuilder(python, "-c", "import site; print(site.getsitepackages()[0])")
      .redirectErrorStream(true).start().let {
        val out = it.inputStream.bufferedReader().readText().trim()
        check(it.waitFor() == 0) { "Failed to get site-packages: $out" }
        Path.of(out)
      }
    val target = sitePackages.resolve("ifed.py")
    val content = resource(this, "templates/pytorch/ifed.py")
    target.toFile().writeText(content)
  }

  private fun buildFederateConfigJson(): Map<String, Any?> {
    val optSpec = spec.optimizer ?: TaskSpec.OptimizerSpec()

    val optimizerParams: Map<String, Any> = when (optSpec.type.uppercase()) {
      "SGD" -> mapOf("momentum" to optSpec.momentum, "weight_decay" to optSpec.weightDecay)
      "ADAM" -> mapOf("beta1" to optSpec.beta1, "beta2" to optSpec.beta2, "weight_decay" to optSpec.weightDecay)
      "ADAMW" -> mapOf("beta1" to optSpec.beta1, "beta2" to optSpec.beta2, "weight_decay" to optSpec.weightDecay)
      else -> error("Unsupported optimizer type: ${optSpec.type}")
    }

    val optimizer = mapOf(
      "lr" to optSpec.lr,
      "type" to optSpec.type.lowercase(),
      "params" to optimizerParams
    )

    val loss = when (spec.loss?.uppercase()) {
      "MSE", "MSELOSS" -> "mse"
      "BCEWITHLOGITS", "BCEWITHLOGITSLOSS" -> "bce_with_logits"
      else -> "cross_entropy"
    }

    val dsSpecs = spec.datasets ?: error("Missing 'datasets' in task.yaml")
    val datasets = mutableMapOf<String, Any>()
    for (dsSpec in dsSpecs) {
      val dsName = dsSpec.name.ifEmpty { dsSpec.builder ?: error("Dataset must have a name or builder") }
      val schema = dsSpec.schema
      if (schema.isEmpty()) {
        if (dsSpec.builder == null) error("Dataset '$dsName' must have a 'schema' field")
        datasets[dsName] = buildMap {
          put("input", emptyList<Any>())
          put("builder", buildMap {
            put("function_name", dsSpec.builder)
            if (dsSpec.base != null) put("base_dataset", dsSpec.base.name)
          })
        }
        continue
      }
      val targetName = spec.target
      val inputNames = spec.inputFields

      val inputFieldNames = inputNames ?: schema.keys.filter { it != targetName }
      val inputFields = inputFieldNames.map { fieldName ->
        val typeStr = schema[fieldName] ?: error("Input field '$fieldName' not found in schema for '$dsName'")
        buildFieldJson(fieldName, typeStr)
      }

      val targetField = if (targetName != null && schema.containsKey(targetName)) {
        buildFieldJson(targetName, schema[targetName]!!)
      } else null

      datasets[dsName] = buildMap {
        put("input", inputFields)
        if (targetField != null) put("target", targetField)
        if (dsSpec.builder != null) {
          put("builder", buildMap {
            put("function_name", dsSpec.builder)
            if (dsSpec.base != null) put("base_dataset", dsSpec.base.name)
            put("output_schema", dsSpec.schema.map { (name, type) -> buildFieldJson(name, type) })
          })
        }
      }
    }

    return mapOf(
      "optimizer" to optimizer,
      "loss" to loss,
      "local_epochs" to (spec.localEpochs ?: 1),
      "batch_size" to (spec.batchSize ?: 32),
      "datasets" to datasets,
    )
  }

  private fun buildFieldJson(name: String, typeStr: String): Map<String, Any> {
    val dtype = parseDTypeName(typeStr)
    val dims = parseDims(typeStr)
    return buildMap {
      put("name", name)
      put("dtype", dtype)
      if (dims.isNotEmpty()) put("dims", dims)
    }
  }

  private fun parseDTypeName(typeStr: String): String {
    return typeStr.substringBefore('[').lowercase()
  }

  private fun parseDims(typeStr: String): List<Int> {
    val bracket = typeStr.indexOf('[')
    if (bracket < 0) return emptyList()
    return typeStr.substring(bracket + 1, typeStr.length - 1)
      .split(",").map { it.trim().toInt() }
  }

  private fun ensureNativeLibs() {
    val np = Platform.native ?: error("Unsupported platform: ${Platform.os}-${Platform.arch}")
    val checksumFile = NATIVE_LIBS_DIR.resolve(".checksum")

    // Read expected version from classpath (embedded by agent module)
    val version = javaClass.getResourceAsStream("/bridge-version.txt")
      ?.bufferedReader()?.readText()?.trim()
      ?: error("bridge-version.txt not found on classpath")

    // Check if already cached with matching version
    if (NATIVE_LIBS_DIR.exists() && checksumFile.exists() && checksumFile.readText().trim() == version) {
      return
    }

    println("Downloading PyTorch native libraries ($version for ${np.id})...")
    val tarballUrl = "$DEPS_BASE_URL/deps/pytorch-agent-bridge/$version/${np.id}-cpu.tar.gz"
    val tarball = Files.createTempFile("pytorch-native-", ".tar.gz")
    val stagingDir = NATIVE_LIBS_DIR.resolveSibling("native-libs-staging")
    try {
      var url = URI(tarballUrl).toURL()
      var redirects = 0
      while (redirects++ < 5) {
        val conn = url.openConnection() as java.net.HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.connect()
        val code = conn.responseCode
        if (code in 301..308) {
          url = URI(conn.getHeaderField("Location")).toURL()
          conn.disconnect()
          continue
        }
        check(code == 200) { "Download failed: HTTP $code" }
        conn.inputStream.use { input ->
          Files.newOutputStream(tarball).use { output -> input.copyTo(output) }
        }
        break
      }
      if (stagingDir.exists()) stagingDir.toFile().deleteRecursively()
      stagingDir.createDirectories()
      TarGz.extract(tarball, stagingDir)
      stagingDir.toFile().listFiles()?.forEach { it.setExecutable(true) }
      stagingDir.resolve(".checksum").toFile().writeText(version)
      // Atomic swap: only replace NATIVE_LIBS_DIR once staging is complete
      if (NATIVE_LIBS_DIR.exists()) NATIVE_LIBS_DIR.toFile().deleteRecursively()
      Files.move(stagingDir, NATIVE_LIBS_DIR)
      println("Native libraries installed to $NATIVE_LIBS_DIR")
    } catch (e: Exception) {
      stagingDir.toFile().deleteRecursively()
      log.warn("Failed to download native libs from $tarballUrl", e)
      println("Warning: could not download native libraries. ifed test may not work.")
      println("  Set IFED_BRIDGE_PATH to a directory with pre-built native libs.")
    } finally {
      Files.deleteIfExists(tarball)
    }
  }

  private fun ensurePythonVenv(): String {
    val python = VENV_DIR.resolve("bin/python")
    if (python.toFile().exists()) {
      return python.toString()
    }

    println("Creating IFED PyTorch environment at $VENV_DIR ...")
    val systemPython = findSystemPython()
    ProcessBuilder(systemPython, "-m", "venv", VENV_DIR.toString())
      .redirectErrorStream(true).start().let {
        val output = it.inputStream.bufferedReader().readText()
        check(it.waitFor() == 0) { "Failed to create venv:\n$output" }
      }

    println("Installing dependencies: ${REQUIRED_PACKAGES.joinToString()}...")
    ProcessBuilder(python.toString(), "-m", "pip", "install", "-q", *REQUIRED_PACKAGES.toTypedArray())
      .redirectErrorStream(true).start().let {
        val output = it.inputStream.bufferedReader().readText()
        if (it.waitFor() != 0) error("Failed to install PyTorch dependencies:\n$output")
        log.debug("pip output: {}", output)
      }

    println("IFED PyTorch environment ready.")
    return python.toString()
  }

  private fun findSystemPython(): String {
    for (candidate in listOf("python3", "python")) {
      try {
        val p = ProcessBuilder(candidate, "--version")
          .redirectErrorStream(true)
          .start()
        val version = p.inputStream.bufferedReader().readText().trim()
        if (p.waitFor() == 0 && version.startsWith("Python 3.")) return candidate
      } catch (_: Exception) {
      }
    }
    error("Python 3 not found. Please install Python 3.10 or later.")
  }

}
