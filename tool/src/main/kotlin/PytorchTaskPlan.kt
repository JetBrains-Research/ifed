package org.jetbrains.ifed.tool

import org.jetbrains.ifed.common.serialize.jsonMapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.common.safetensors.SafetensorsInspector
import org.jetbrains.ifed.common.std.Platform
import org.jetbrains.ifed.common.std.TarGz
import org.jetbrains.ifed.common.std.Zip
import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.pytorch.common.DatasetJson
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
    private val NATIVE_LIBS_DIR: Path
      get() = IFED_PYTORCH_HOME.resolve("native-libs")
    private val DEPS_BASE_URL = System.getenv("IFED_DEPS_BASE_URL")
      ?: "https://packages.jetbrains.team/files/p/fed/fedor/ifed"
  }

  override val engine = ExecutionEngineType.PYTORCH
  override val filename = "plan.pt"
  override val simulationHint = "Hint: 'print(\"your message\")' in plan.py for tracing"

  private val spec by lazy { parseTaskSpec(taskDir) }

  private fun resolveVenv(): Path {
    findPytorchVenv(taskDir)?.let { return it }

    // No local .venv inside the project — fall back to the shared interpreter
    // created by `ifed task init --global` (or by the scaffold).
    PytorchPaths.IFED_PYTORCH_HOME
      ?.resolve("venv")
      ?.takeIf { it.toFile().isDirectory && it.resolve("bin/python").toFile().exists() }
      ?.let { return it }

    error(
      "No Python venv found for task '$taskDir'. " +
        "Run `ifed task init $taskDir` (local) or `ifed task init $taskDir --global` first."
    )
  }

  private val compiled by lazy {
    val planPy = taskDir.resolve("plan.py")
    require(planPy.toFile().exists()) { "plan.py not found in $taskDir" }
    PytorchCompiler.compile(resolveVenv(), planPy, tmpDir, extractConfig = true)
  }

  override fun serialize(): PlanArtifacts {
    val result = compiled
    val serverPlanOutput = tmpDir.resolve("server_plan.pt")
    val agentPlanOutput = tmpDir.resolve("agent_plan.pt")

    val config = result.federateConfig ?: error("federate_config() extraction failed")
    val ifedPy = tmpDir.resolve("ifed.py").also {
      it.toFile().writeText(resource(this, "ifed.py"))
    }
    val planPy = taskDir.resolve("plan.py")
    val siblingPyFiles = collectPlanSiblings(taskDir, planPy)
    PytorchServerPlanBundle(planPy, ifedPy, siblingPyFiles).save(serverPlanOutput)
    PytorchAgentPlanBundle(result.modelPt, config, result.builderPts).save(agentPlanOutput)

    return PlanArtifacts(serverPlanOutput, agentPlanOutput)
  }

  /**
   * Top-level `.py` files in the task directory other than `plan.py` itself.
   * The server bundle re-extracts them alongside `server.py` so the user's
   * `from <sibling> import …` statements resolve at runtime, mirroring the
   * `sys.path` setup the agent-side compiler does at compile time.
   *
   * Anything that isn't a top-level `.py` (subdirs, `pyproject.toml`,
   * `__pycache__`) is left out — multi-file plans flatten into the same dir.
   */
  private fun collectPlanSiblings(dir: Path, planPath: Path): List<Path> {
    val planAbs = planPath.toAbsolutePath().normalize()
    return Files.list(dir).use { stream ->
      stream.filter { p ->
        p.toFile().isFile &&
          p.fileName.toString().endsWith(".py") &&
          p.toAbsolutePath().normalize() != planAbs
      }.sorted().toList()
    }
  }

  override fun template(): Path {
    val projectName = taskDir.fileName.toString()
    for (filename in listOf("plan.py", "pyproject.toml", "README.md")) {
      val file = taskDir.resolve(filename)
      val raw = resource(this, "templates/pytorch/$filename")
      val content = if (filename == "pyproject.toml") raw.replace("{{taskName}}", projectName) else raw
      file.toFile().writeText(content)
    }
    return taskDir.resolve("plan.py")
  }

  override fun view(stateFile: Path): String {
    StateZip.unzipState(stateFile.toString()).use { stateDir ->
      val tensorsFile = Path.of(stateDir.path, "tensors.safetensors")
      require(tensorsFile.exists()) { "State ZIP does not contain tensors.safetensors" }

      val stats = SafetensorsInspector.readStats(tensorsFile)

      val metadataFile = Path.of(stateDir.path, "metadata.json")
      val metadata: Map<String, Any?>? = if (metadataFile.exists()) {
        @Suppress("UNCHECKED_CAST")
        jsonMapper().readValue(metadataFile.toFile(), Map::class.java) as Map<String, Any?>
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
    val config = compiled.federateConfig ?: return emptyMap()
    val taskDatasets = spec.datasets
    return buildMap {
      for ((dsName, ds) in config.datasets) {
        val builder = config.builders?.get(dsName)
        if (builder != null) {
          if (builder.kind == "generator") continue
          if (builder.kind == "transformer") {
            val baseName = builder.baseDataset ?: continue
            val schema = builder.baseSchema?.associate { it.name to it.dtype }
              ?: ds.toFieldNameMap()
            put(baseName, schema)
            continue
          }
        }
        val taskDs = taskDatasets?.find { it.name == dsName || it.alias == dsName }
        val finalName = taskDs?.name?.ifEmpty { null } ?: dsName
        put(finalName, ds.toFieldNameMap())
      }
    }
  }

  private fun DatasetJson.toFieldNameMap(): Map<String, String> = buildMap {
    for (f in fields) put(f.name, f.dtype)
  }

  override suspend fun test() = withContext(Dispatchers.IO) {
    val venv = resolveVenv()
    val python = venv.resolve("bin/python").toString()
    ensureNativeLibs()
    val planPy = taskDir.resolve("plan.py")
    val bridgePath = System.getenv("IFED_BRIDGE_PATH")
      ?: System.getProperty("IFED_BRIDGE_PATH")
      ?: NATIVE_LIBS_DIR.takeIf { it.toFile().isDirectory }?.toAbsolutePath()?.toString()
    val process = ProcessBuilder(python, planPy.toString())
      .inheritIO()
      .apply {
        environment()["PYTHONPATH"] = taskDir.toAbsolutePath().toString()
        if (bridgePath != null) environment()["IFED_BRIDGE_PATH"] = bridgePath
      }
      .start()

    val exitCode = process.waitFor()
    if (exitCode != 0) error("test() failed with exit code $exitCode")
  }

  internal fun ensureNativeLibs() {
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
}
