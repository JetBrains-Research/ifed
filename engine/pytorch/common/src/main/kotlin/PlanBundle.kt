package org.jetbrains.ifed.engine.pytorch.common

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.common.std.Zip
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

class PytorchServerPlanBundle private constructor(
  private val serverPaths: List<Path>,
  private val tmpDir: Path?,
) : AutoCloseable {
  constructor(serverPaths: List<Path>) : this(serverPaths, null)

  val serverDir: Path get() = tmpDir ?: error("serverDir is only available after load()")

  companion object {
    /** The cloudpickled server callbacks — the plan itself, as the server sees it. */
    const val CALLBACKS_PKL = "callbacks.pkl"

    private const val PYPROJECT_TOML = "pyproject.toml"

    // Bundles compiled before the executor stopped installing per-task dependencies carry
    // an env/pyproject.toml. Nothing reads it now, so it is skipped rather than rejected.
    private const val ENV_PREFIX = "env/"

    // Single source of bundle-exclusion rules, applied at every path depth.
    private fun isIgnoredDir(name: String) = name == "__pycache__" || name.endsWith(".egg-info")
    private fun isIgnoredFile(name: String) = name.endsWith(".pyc")

    suspend fun load(source: Path): PytorchServerPlanBundle =
      load(source, Files.createTempDirectory("server-plan").toRealPath())

    suspend fun load(source: Path, scratchDir: Path): PytorchServerPlanBundle = withContext(Dispatchers.IO) {
      val targetDir = scratchDir.normalize()
      ZipFile(source.toFile()).use { zip ->
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
          val e = entries.nextElement()
          if (e.isDirectory) continue
          val name = e.name
          if (name == PYPROJECT_TOML || name.startsWith(ENV_PREFIX)) continue
          // Preserve package directory structure so `import <pkg>` resolves against the plan dir.
          val out = targetDir.resolve(name).normalize()
          require(out.startsWith(targetDir)) { "Zip entry escapes target directory: $name" }
          Files.createDirectories(out.parent)
          zip.getInputStream(e).use { it.copyTo(out.toFile().outputStream()) }
          // Python's open() follows links, so a symlinked entry would read outside the plan dir.
          require(!Files.isSymbolicLink(out)) { "Zip entry is a symlink: $name" }
        }
      }
      check(Files.isRegularFile(targetDir.resolve(CALLBACKS_PKL))) {
        "$CALLBACKS_PKL not found in server plan: $source. The plan carries the server callbacks " +
          "as a cloudpickled bundle; recompile the plan with a current ifed client and re-submit."
      }
      PytorchServerPlanBundle(emptyList(), targetDir)
    }
  }

  fun save(target: Path) {
    check(tmpDir == null) { "save() is not supported on a bundle produced by load()" }
    Zip.create(target) {
      for (p in serverPaths) {
        if (p.toFile().isDirectory) {
          if (!isIgnoredDir(p.fileName.toString())) saveDir(p)
        } else {
          val name = p.fileName.toString()
          if (!isIgnoredFile(name)) entry(name, p)
        }
      }
    }
  }

  private fun Zip.ZipBuilder.saveDir(dir: Path) {
    val base = dir.toAbsolutePath().normalize()
    val dirName = dir.fileName.toString()
    Files.walk(dir).use { stream ->
      stream.filter { it.toFile().isFile }.forEach { f ->
        val rel = base.relativize(f.toAbsolutePath().normalize())
        val parts = (0 until rel.nameCount).map { rel.getName(it).toString() }
        if (parts.dropLast(1).any { isIgnoredDir(it) } || isIgnoredFile(parts.last())) return@forEach
        entry("$dirName/${parts.joinToString("/")}", f)
      }
    }
  }

  override fun close() {
    tmpDir?.let { deleteRecursivelyNoFollow(it) }
  }
}

class PytorchAgentPlanBundle private constructor(
  val modelPtPath: Path,
  private val configBytes: ByteArray,
  private val tmpDir: Path?,
) : AutoCloseable {
  /** Forward the compiler's config.json verbatim — the full contract reaches the C++ bridge unchanged. */
  constructor(modelPtPath: Path, configJson: Path) :
    this(modelPtPath, Files.readAllBytes(configJson), null)

  /** In-memory config for tests; serializes the modeled subset (model_class + datasets). */
  constructor(modelPtPath: Path, config: FederateConfigJson) :
    this(modelPtPath, config.toJsonString().toByteArray(), null)

  val config: FederateConfigJson by lazy { FederateConfigJson.parse(String(configBytes)) }

  companion object {
    private const val MODEL_PT = "model.pt"
    private const val CONFIG_JSON = "config.json"

    suspend fun load(source: Path): PytorchAgentPlanBundle = withContext(Dispatchers.IO) {
      val targetDir = Files.createTempDirectory("agent-plan").toRealPath()
      Zip.extract(source, targetDir)
      val modelPt = targetDir.resolve(MODEL_PT)
      val configBytes = Files.readAllBytes(targetDir.resolve(CONFIG_JSON))
      PytorchAgentPlanBundle(modelPt, configBytes, targetDir)
    }
  }

  val configJsonPath: Path
    get() = tmpDir?.resolve(CONFIG_JSON)
      ?: error("configJsonPath is only available after load(), not on a freshly constructed bundle")

  fun save(target: Path) {
    Zip.create(target) {
      entry(MODEL_PT, modelPtPath)
      entry(CONFIG_JSON, configBytes)
    }
  }

  override fun close() {
    tmpDir?.let { deleteRecursivelyNoFollow(it) }
  }
}
