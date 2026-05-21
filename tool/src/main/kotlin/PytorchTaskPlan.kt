package org.jetbrains.ifed.tool

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.common.std.Platform
import org.jetbrains.ifed.common.std.TarGz
import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.pytorch.common.DatasetJson
import org.jetbrains.ifed.engine.pytorch.common.PytorchAgentPlanBundle
import org.jetbrains.ifed.engine.pytorch.common.PytorchCompiler
import org.jetbrains.ifed.engine.pytorch.common.PytorchPaths
import org.jetbrains.ifed.engine.pytorch.common.PytorchServerPlanBundle
import org.jetbrains.ifed.engine.pytorch.server.PytorchTaskEnvironment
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

    private fun httpsGet(url: String): java.net.HttpURLConnection {
      var cur = URI(url).toURL()
      var redirects = 0
      while (redirects++ < 5) {
        val conn = cur.openConnection() as java.net.HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.connect()
        val code = conn.responseCode
        if (code in 301..308) {
          val next = URI(conn.getHeaderField("Location")).toURL()
          require(next.protocol == "https") { "Refusing non-HTTPS redirect to $next" }
          cur = next
          conn.disconnect()
          continue
        }
        check(code == 200) { "HTTP $code from $url" }
        return conn
      }
      error("Too many redirects for $url")
    }

    private fun fetchText(url: String): String =
      httpsGet(url).inputStream.use { it.bufferedReader().readText().trim() }

    private fun downloadFile(url: String, target: Path) {
      httpsGet(url).inputStream.use { input ->
        Files.newOutputStream(target).use { output -> input.copyTo(output) }
      }
    }
  }

  override val engine = ExecutionEngineType.PYTORCH
  override val filename = "plan.pt"
  override val simulationHint = "Hint: 'print(\"your message\")' in plan.py for tracing"

  override fun ensureEnvironment(serverAlias: String?) {
    val alias = serverAlias ?: "prod"
    val serverUrl = resolveServer(alias)
    PytorchVenvCache.ensureCache(alias, serverUrl)
    val cacheVenv = PytorchPaths.cacheVenv(alias)
    val shared = PytorchPaths.VENV_DIR
    if (!shared.toFile().exists()) {
      java.nio.file.Files.createSymbolicLink(shared, cacheVenv.toAbsolutePath())
    }
    val catalog = PytorchTaskEnvironment.catalog
    val pyprojectContent = taskDir.resolve("pyproject.toml")
      .takeIf { it.exists() }?.readText() ?: ""
    PytorchVenvCache.ensureTaskVenv(taskDir, cacheVenv, pyprojectContent, catalog)
    ensureNativeLibs()
  }

  private val spec by lazy { parseTaskSpec(taskDir) }

  private fun resolveVenv(): Path {
    val taskVenv = taskDir.resolve(".venv").toAbsolutePath()
    if (taskVenv.resolve("bin/python").toFile().exists()) return taskVenv
    println("Setting up Python environment...")
    ensureEnvironment()
    return taskVenv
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
    val planPy = taskDir.resolve("plan.py")
    val siblings = collectPlanSiblings(taskDir, planPy)
    val pyprojectPath = taskDir.resolve("pyproject.toml")
    require(pyprojectPath.exists()) { "pyproject.toml not found in $taskDir" }
    PytorchServerPlanBundle(planPy, siblings, pyprojectPath).save(serverPlanOutput)
    PytorchAgentPlanBundle(result.modelPt, config, result.builderPts).save(agentPlanOutput)

    return PlanArtifacts(serverPlanOutput, agentPlanOutput)
  }

  /** Top-level `.py` files (other than plan.py) so the server bundle's
   * `from <sibling> import …` resolves at runtime. */
  private fun collectPlanSiblings(dir: Path, planPath: Path): List<Path> {
    val planAbs = planPath.toAbsolutePath().normalize()
    val keep = setOf("py")
    return Files.list(dir).use { stream ->
      stream.filter { p ->
        p.toFile().isFile &&
          p.fileName.toString().substringAfterLast('.', "") in keep &&
          p.toAbsolutePath().normalize() != planAbs
      }.sorted().toList()
    }
  }

  override fun template(): Path {
    val projectName = taskDir.fileName.toString()
    for (filename in listOf("plan.py", "README.md")) {
      val file = taskDir.resolve(filename)
      file.toFile().writeText(resource(this, "templates/pytorch/$filename"))
    }
    val version = PytorchTaskEnvironment.ifedVersion
    taskDir.resolve("pyproject.toml").toFile().writeText(
      """
      |[project]
      |name = "$projectName"
      |requires-python = ">=3.10"
      |dependencies = [
      |    "ifed-pytorch-sdk==$version",
      |    "ifed-pytorch-player==$version",
      |]
      |
      |[tool.uv]
      |extra-index-url = ["https://packages.jetbrains.team/pypi/p/fed/python/simple/"]
      """.trimMargin() + "\n"
    )
    return taskDir.resolve("plan.py")
  }

  override fun view(stateFile: Path): String {
    val venv = resolveVenv()
    val python = venv.resolve("bin/python").toString()
    val script = """
import sys
import torch

state_path = sys.argv[1]
m = torch.jit.load(state_path)
state = m.get_state()  # plain Python tuple — NamedTuple typing strips at the IValue boundary

for field in state:
    if isinstance(field, dict) and field:
        first_value = next(iter(field.values()))
        if isinstance(first_value, torch.Tensor):
            print(f"dict[str, Tensor] (size={len(field)}):")
            for k, t in field.items():
                print(f"  {k} -> {list(t.shape)}")
        else:
            print(repr(field))
    else:
        s = repr(field)
        if len(s) > 120:
            s = s[:117] + "..."
        print(s)
"""
    val scriptFile = tmpDir.resolve("view_state.py").toFile()
    scriptFile.parentFile.mkdirs()
    scriptFile.writeText(script)
    val pb = ProcessBuilder(python, scriptFile.absolutePath, stateFile.toString())
      .redirectErrorStream(true)
    val proc = pb.start()
    val output = proc.inputStream.bufferedReader().readText()
    val exitCode = proc.waitFor()
    if (exitCode != 0) error("view() failed with exit code $exitCode:\n$output")
    return output
  }

  override fun prepareInitState(statePath: Path): Path = statePath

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
    ensureNativeLibs()
    val python = venv.resolve("bin/python").toString()
    val planPy = taskDir.resolve("plan.py")
    val bridgePath = System.getenv("IFED_BRIDGE_PATH")
      ?: System.getProperty("IFED_BRIDGE_PATH")
      ?: NATIVE_LIBS_DIR.takeIf { it.toFile().isDirectory }?.toAbsolutePath()?.toString()
    val process = ProcessBuilder(python, planPy.fileName.toString())
      .inheritIO()
      .directory(taskDir.toFile())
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

    val version = javaClass.getResourceAsStream("/bridge-version.txt")
      ?.bufferedReader()?.readText()?.trim()
      ?: error("bridge-version.txt not found on classpath")

    if (NATIVE_LIBS_DIR.exists() && checksumFile.exists() && checksumFile.readText().trim() == version) {
      return
    }

    // IFED_BRIDGE_PATH / pytorch.native.libs: skip HTTP download, use a
    // pre-built bridge directly (tests + dev workflows).
    val localBridgePath = System.getenv("IFED_BRIDGE_PATH")
      ?: System.getProperty("IFED_BRIDGE_PATH")
      ?: System.getProperty("pytorch.native.libs")
    if (localBridgePath != null) {
      val src = Path.of(localBridgePath)
      if (src.toFile().isDirectory) {
        val stagingDir = NATIVE_LIBS_DIR.resolveSibling("native-libs-staging")
        if (stagingDir.exists()) stagingDir.toFile().deleteRecursively()
        stagingDir.createDirectories()
        src.toFile().listFiles()?.forEach { f ->
          val target = stagingDir.resolve(f.name)
          Files.copy(f.toPath(), target)
          target.toFile().setExecutable(true)
        }
        stagingDir.resolve(".checksum").toFile().writeText(version)
        if (NATIVE_LIBS_DIR.exists()) NATIVE_LIBS_DIR.toFile().deleteRecursively()
        Files.move(stagingDir, NATIVE_LIBS_DIR)
        log.debug("Linked PyTorch native libraries from $src (version $version)")
        return
      }
    }

    println("Downloading PyTorch native libraries ($version for ${np.id})...")
    val tarballUrl = "$DEPS_BASE_URL/deps/pytorch-agent-bridge/$version/${np.id}-cpu.tar.gz"
    val shaUrl = "$tarballUrl.sha256"
    val tarball = Files.createTempFile("pytorch-native-", ".tar.gz")
    val stagingDir = NATIVE_LIBS_DIR.resolveSibling("native-libs-staging")
    try {
      val expectedSha = fetchText(shaUrl)
      check(expectedSha.isNotEmpty()) { "Empty SHA-256 sidecar at $shaUrl" }

      downloadFile(tarballUrl, tarball)

      val md = java.security.MessageDigest.getInstance("SHA-256")
      Files.newInputStream(tarball).use { stream ->
        val buf = ByteArray(64 * 1024)
        while (true) {
          val n = stream.read(buf)
          if (n <= 0) break
          md.update(buf, 0, n)
        }
      }
      val actualSha = md.digest().joinToString("") { "%02x".format(it) }
      check(actualSha.equals(expectedSha, ignoreCase = true)) {
        "Checksum mismatch: expected $expectedSha, got $actualSha"
      }
      if (stagingDir.exists()) stagingDir.toFile().deleteRecursively()
      stagingDir.createDirectories()
      TarGz.extract(tarball, stagingDir)
      stagingDir.toFile().listFiles()?.forEach { it.setExecutable(true) }
      stagingDir.resolve(".checksum").toFile().writeText(version)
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
