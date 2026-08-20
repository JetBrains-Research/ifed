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

    suspend fun load(source: Path): PytorchServerPlanBundle =
      load(source, Files.createTempDirectory("server-plan").toRealPath())

    // Flat by contract: the plan's code travels inside callbacks.pkl, so the bundle is a
    // handful of files with fixed names and never a package tree to import.
    suspend fun load(source: Path, scratchDir: Path): PytorchServerPlanBundle = withContext(Dispatchers.IO) {
      val targetDir = scratchDir.normalize()
      ZipFile(source.toFile()).use { zip ->
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
          val e = entries.nextElement()
          if (e.isDirectory) continue
          val out = targetDir.resolve(e.name).normalize()
          require(out.parent == targetDir) { "Zip entry is not a flat bundle file: ${e.name}" }
          zip.getInputStream(e).use { it.copyTo(out.toFile().outputStream()) }
          // Python's open() follows links, so a symlinked entry would read outside the plan dir.
          require(!Files.isSymbolicLink(out)) { "Zip entry is a symlink: ${e.name}" }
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
        require(!p.toFile().isDirectory) { "Server plan is flat; not a directory: $p" }
        entry(p.fileName.toString(), p)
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
