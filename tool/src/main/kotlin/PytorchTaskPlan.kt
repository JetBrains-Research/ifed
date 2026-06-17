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
  private val venvDir = (workspaceDir ?: taskDir).resolve(".venv")
  override val engine = ExecutionEngineType.PYTORCH
  override val filename = "plan.pt"   // ytodo: remove
  override val sourceName = "plan.py"
  override val simulationHint = "Hint: 'print(\"your message\")' in sources for tracing"
  private val spec by lazy { parseTaskSpec(taskDir) }
  private val compiled by lazy { PytorchCompiler.compile(venvDir, taskDir, tmpDir) }

  override suspend fun validate(executor: ExecutorApi, server: String) {
    val catalog = executor.catalog()
    val pyproject = taskDir.resolve("pyproject.toml")
    require(pyproject.exists()) { "pyproject.toml not found in $taskDir" }
    val pytorchCatalog = catalog.dependencies["pytorch"] ?: error("Catalog does not contain pytorch dependencies")
    val deps = Pyproject.parse(pyproject.readText(), pytorchCatalog)
    Pyproject.validateAgainstCatalog(deps, pytorchCatalog, server)
  }

  override suspend fun compile(): PlanArtifacts {
    prepare(verbose = false)
    val result = compiled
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

  override suspend fun view(stateFile: Path): String {
    prepare()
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
    return Shell.run(
      listOf("uv", "run", "python", scriptFile.absolutePath, stateFile.toAbsolutePath().toString()),
      dir = taskDir,
    )
  }

  override fun datasetFields(): Map<String, Map<String, String>> {
    val config = compiled.federateConfig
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
