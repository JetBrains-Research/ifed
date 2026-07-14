package org.jetbrains.ifed.tool

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
  require(Pyproject.hasWorkspaceTable(pyproject.readText())) {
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
  // Gradle integration tests provide a locked workspace venv so generated
  // task projects do not resolve the published IFED packages again.
  private val testVenvDir = System.getProperty("pytorch.test.venv")?.let { Path.of(it) }
  private val venvDir = workspaceDir?.resolve(".venv") ?: testVenvDir ?: taskDir.resolve(".venv")
  private val testPython = testVenvDir?.takeIf { workspaceDir == null }?.resolve("bin/python")
  override val engine = ExecutionEngineType.PYTORCH
  override val filename = "plan.pt"   // ytodo: remove
  override val sourceName = "plan.py"
  override val simulationHint = "Hint: 'print(\"your message\")' in sources for tracing"
  private val spec by lazy { parseTaskSpec(taskDir) }
  private var compiledResult: PytorchCompiler.CompileResult? = null
  private fun compiled(seedDir: Path? = null): PytorchCompiler.CompileResult =
    compiledResult ?: PytorchCompiler.compile(venvDir, taskDir, tmpDir, seedDir).also { compiledResult = it }

  override suspend fun validate(executor: ExecutorApi, server: String) {
    val catalog = executor.catalog()
    val pyproject = taskDir.resolve("pyproject.toml")
    require(pyproject.exists()) { "pyproject.toml not found in $taskDir" }
    val pytorchCatalog = catalog.dependencies["pytorch"] ?: error("Catalog does not contain pytorch dependencies")
    val deps = Pyproject.parse(pyproject.readText(), pytorchCatalog)
    Pyproject.validateAgainstCatalog(deps, pytorchCatalog, server)
  }

  override suspend fun compile(seedDir: Path?): PlanArtifacts {
    prepare(verbose = false)
    val result = compiled(seedDir)
    val serverPlanOutput = tmpDir.resolve("server_plan.pt")
    val agentPlanOutput = tmpDir.resolve("agent_plan.pt")
    val serverDir = tmpDir.resolve("server")
    val serverPaths = collectServerPaths(serverDir)
    val pyprojectPath = taskDir.resolve("pyproject.toml")
    require(pyprojectPath.exists()) { "pyproject.toml not found in $taskDir" }
    PytorchServerPlanBundle(serverPaths, pyprojectPath).save(serverPlanOutput)
    PytorchAgentPlanBundle(result.modelPt, result.configJson).save(agentPlanOutput)
    return PlanArtifacts(serverPlanOutput, agentPlanOutput, initialState = result.initState)
  }

  private fun collectServerPaths(dir: Path): List<Path> {
    // Package directories are passed through verbatim; PlanBundle owns content exclusion.
    return Files.list(dir).use { stream ->
      stream.filter { p ->
        p.toFile().isDirectory || p.fileName.toString().substringAfterLast('.', "") == "py"
      }.sorted().toList()
    }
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
    val script = """
import sys, os
from ifed_server import load_plan_module, load_state, get_param_type

server_dir, state_file, out_dir = sys.argv[1], sys.argv[2], sys.argv[3]
plan = load_plan_module(server_dir)
if hasattr(plan, "export"):
    state = load_state(state_file, get_param_type(plan, "prepare", 0))
    os.makedirs(out_dir, exist_ok=True)
    plan.export(state, out_dir)
    os.remove(state_file)  # export() produced the real output; drop the raw blob
else:
    print("plan defines no export(); raw state left at " + state_file)
"""
    val scriptFile = tmpDir.resolve("export_state.py").toFile()
    scriptFile.parentFile.mkdirs()
    scriptFile.writeText(script)
    val python = testPython?.toString() ?: "uv"
    val args = if (testPython == null) listOf("run", "python") else emptyList()
    val out = Shell.run(
      listOf(python) + args + listOf(scriptFile.absolutePath,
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
    val command = testPython?.let { listOf(it.toString(), entry.fileName.toString()) }
      ?: listOf("uv", "run", "python", entry.fileName.toString())
    Shell.run(command, dir = taskDir) { line ->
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
    if (workspaceDir == null && testVenvDir != null) return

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
