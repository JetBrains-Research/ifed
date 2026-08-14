package org.jetbrains.ifed.tool

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.common.pyruntime.PythonRuntimeProbe
import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.pytorch.common.*
import org.jetbrains.ifed.executor.api.ExecutorApi
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readText

// Workspace support is a PyTorch concern; the generic commands forward the raw --workspace
// string and this plan resolves it, keeping the uv-workspace details out of the command layer.
private fun resolveWorkspace(workspace: String?, taskDir: Path): Path? {
  if (workspace == null) return null
  val root = Path.of(workspace).toAbsolutePath().normalize()
  require(root.exists() && root.isDirectory()) {
    "Workspace '$workspace' does not exist or is not a directory"
  }
  val pyproject = root.resolve("pyproject.toml")
  require(pyproject.exists()) { "Workspace '$root' has no pyproject.toml" }
  require(UvWorkspace.declaresWorkspace(pyproject.readText())) {
    "Workspace '$root' pyproject.toml has no [tool.uv.workspace] table"
  }
  // Compare real paths so symlinked roots (e.g. /tmp -> /private/tmp) still match.
  val rootReal = root.toRealPath()
  val taskReal = taskDir.toAbsolutePath().toRealPath()
  require(taskReal.startsWith(rootReal)) { "Task directory '$taskReal' is not inside workspace '$rootReal'" }
  return rootReal
}

class PytorchTaskPlan(
  private val taskDir: Path,
  private val tmpDir: Path,
  workspace: String? = null,
) : TaskPlan {
  private val workspaceDir: Path? = resolveWorkspace(workspace, taskDir)
  // Local dev, mirroring IFED_BRIDGE_PATH: compile against an already-provisioned venv rather
  // than resolving this task's pins, so repo sources can be tested before they are published.
  private val prebuiltVenv: Path? =
    System.getenv("IFED_PYTHON_VENV")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
  private val venvDir = prebuiltVenv ?: (workspaceDir ?: taskDir).resolve(".venv")
  override val engine = ExecutionEngineType.PYTORCH
  override val filename = "plan.pt"   // ytodo: remove
  override val sourceName = "plan.py"
  override val serverComputesInitialState = false
  override val simulationHint = "Hint: 'print(\"your message\")' in sources for tracing"
  private val spec by lazy { parseTaskSpec(taskDir) }

  private var compiledResult: PytorchCompiler.CompileResult? = null
  private fun compiled(seedDir: Path? = null): PytorchCompiler.CompileResult =
    compiledResult ?: PytorchCompiler.compile(venvDir, taskDir, tmpDir, seedDir).also { compiledResult = it }

  override suspend fun validate(executor: ExecutorApi, server: String) {
    val catalog = executor.catalog()
    val pytorchCatalog = catalog.dependencies["pytorch"] ?: error("Catalog does not contain pytorch dependencies")
    // Only a pre-flight: what the plan was actually built with is stamped in the bundle
    // and enforced when the executor loads it. This just fails before the upload.
    validatePythonVersion(pytorchCatalog[PytorchRuntime.PYTHON], server)
  }

  private fun validatePythonVersion(serverPython: String?, server: String) {
    require(!serverPython.isNullOrBlank()) {
      "$server does not report its Python version, so the executor is too old for this CLI. " +
        "The server plan now carries version-specific bytecode, which cannot be published " +
        "without knowing the Python minor that will load it. Upgrade $server, or target a " +
        "server that reports its Python version."
    }
    val local = PythonRuntimeProbe.probe(venvDir).version
    require(local == serverPython) {
      "Python version mismatch: the task venv runs $local, $server runs $serverPython. " +
        "The server plan is compiled for one Python minor and cannot be loaded by another. " +
        "Recreate the task venv on Python $serverPython (set requires-python in " +
        "$taskDir/pyproject.toml)."
    }
  }

  override suspend fun compile(seedDir: Path?): PlanArtifacts {
    prepare(verbose = false)
    val result = compiled(seedDir)
    val serverPlanOutput = tmpDir.resolve("server_plan.pt")
    val agentPlanOutput = tmpDir.resolve("agent_plan.pt")
    val serverDir = tmpDir.resolve("server")
    val serverPaths = collectServerPaths(serverDir)
    PytorchServerPlanBundle(serverPaths).save(serverPlanOutput)
    PytorchAgentPlanBundle(result.modelPt, result.configJson).save(agentPlanOutput)
    return PlanArtifacts(serverPlanOutput, agentPlanOutput, initialState = result.initState)
  }

  private fun collectServerPaths(dir: Path): List<Path> {
    // The compiler owns what lands here; PlanBundle owns content exclusion.
    val paths = Files.list(dir).use { it.sorted().toList() }
    require(paths.any { it.fileName.toString() == PytorchServerPlanBundle.CALLBACKS_PKL }) {
      "Compiled server plan has no ${PytorchServerPlanBundle.CALLBACKS_PKL}: the plan defines none of " +
        "prepare(), aggregate(), finalize(). Define all three and re-run."
    }
    return paths
  }

  override fun template(): Path {
    for (filename in listOf("plan.py", "README.md", "pyproject.toml")) {
      val file = taskDir.resolve(filename)
      file.toFile().writeText(resource(this, "templates/pytorch/$filename"))
    }

    return taskDir.resolve("plan.py")
  }

  override suspend fun export(stateFile: Path, outDir: Path) {
    val serverDir = tmpDir.resolve("server")
    if (!serverDir.exists()) return  // no compiled bundle (e.g. standalone wait) — leave raw blob
    // export() runs where the plan source is, so it never travels in the server bundle
    val script = """
import sys, os
from ifed.compiler.plan import _load_plan
from ifed.phases import CALLBACKS_NAME, load_state, server_state_cls

server_dir, state_file, out_dir = sys.argv[1], sys.argv[2], sys.argv[3]
export = None
for module in _load_plan(os.getcwd())[0]:
    fn = getattr(module, "export", None)
    if callable(fn):
        export = fn
        break
if export is not None:
    state = load_state(state_file, server_state_cls(os.path.join(server_dir, CALLBACKS_NAME)))
    os.makedirs(out_dir, exist_ok=True)
    export(state, out_dir)
    os.remove(state_file)  # export() produced the real output; drop the raw blob
"""
    val scriptFile = tmpDir.resolve("export_state.py").toFile()
    scriptFile.parentFile.mkdirs()
    scriptFile.writeText(script)
    val out = Shell.run(
      listOf("uv", "run", "python", scriptFile.absolutePath,
        serverDir.toAbsolutePath().toString(),
        stateFile.toAbsolutePath().toString(),
        outDir.toAbsolutePath().toString()),
      dir = taskDir,
    )
    if (out.isNotBlank()) println(out.trim())
  }

  override fun datasetFields(): Map<String, Map<String, String>> {
    val config = compiled().federateConfig
    val taskDatasets = spec.datasets
    return buildMap {
      for ((dsName, ds) in config.datasets) {
        val taskDs = taskDatasets?.find { it.name == dsName || it.alias == dsName }
        val finalName = taskDs?.name?.ifEmpty { null } ?: dsName
        put(finalName, ds.toFieldNameMap())
      }
    }
  }

  private fun DatasetJson.toFieldNameMap(): Map<String, String> = buildMap {
    for ((name, dtype) in fields) put(name, dtype)
  }

  override suspend fun test(): Unit = withContext(Dispatchers.IO) {
    val entry = findMainEntry(taskDir)
    Shell.run(listOf("uv", "run", "python", entry.fileName.toString()), dir = taskDir) { line ->
      println(line)
    }
  }

  private fun findMainEntry(dir: Path): Path {
    val mainGuard = Regex("""(?m)^if\s+__name__\s*==\s*["']__main__["']\s*:""")
    val matches = Files.list(dir).use { stream ->
      stream.filter { it.fileName.toString().substringAfterLast('.', "") == "py" }
        .filter { mainGuard.containsMatchIn(it.readText()) }
        .sorted()
        .toList()
    }
    return when (matches.size) {
      0 -> error("no .py defines `if __name__ == \"__main__\"`; add a test() runner")
      1 -> matches.single()
      else -> error("multiple files define `__main__`: ${matches.joinToString { it.fileName.toString() }}; keep exactly one")
    }
  }

  override suspend fun prepare() = prepare(verbose = true)

  private suspend fun prepare(verbose: Boolean) {
    if (prebuiltVenv != null) return  // already provisioned; nothing to resolve
    try {
      Shell.run(listOf("uv", "--version"))
    } catch (e: Exception) {
      error("uv is required to prepare PyTorch task environments. Install uv and retry. ${e.message}")
    }

    val cmd = if (workspaceDir != null) listOf("uv", "sync", "--all-packages") else listOf("uv", "sync")
    val dir = workspaceDir ?: taskDir
    if (verbose) {
      Shell.run(cmd, dir = dir) { line -> println(line) }
    } else {
      Shell.run(cmd, dir = dir)
    }
  }
}
