package org.jetbrains.ifed.engine.pytorch.common

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.common.std.Zip
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

class PytorchServerPlanBundle private constructor(
  val serverPyPath: Path,
  val ifedPyPath: Path,
  private val tmpDir: Path?,
) : AutoCloseable {
  constructor(serverPyPath: Path, ifedPyPath: Path) : this(serverPyPath, ifedPyPath, null)

  companion object {
    private const val SERVER_PY = "server.py"
    private const val IFED_PY = "ifed.py"

    suspend fun load(source: Path): PytorchServerPlanBundle = withContext(Dispatchers.IO) {
      val targetDir = Files.createTempDirectory("server-plan").toRealPath()
      val serverPy = targetDir.resolve(SERVER_PY)
      val ifedPy = targetDir.resolve(IFED_PY)
      ZipFile(source.toFile()).use { zip ->
        val entry = zip.getEntry(SERVER_PY)
          ?: throw IllegalStateException("$SERVER_PY not found in server plan: $source")
        zip.getInputStream(entry).use { input ->
          serverPy.toFile().writeBytes(input.readBytes())
        }
        val ifedEntry = zip.getEntry(IFED_PY)
          ?: throw IllegalStateException("$IFED_PY not found in server plan: $source")
        zip.getInputStream(ifedEntry).use { input ->
          ifedPy.toFile().writeBytes(input.readBytes())
        }
      }
      PytorchServerPlanBundle(serverPy, ifedPy, targetDir)
    }
  }

  fun save(target: Path) {
    Zip.create(target) {
      entry(SERVER_PY, serverPyPath)
      entry(IFED_PY, ifedPyPath)
    }
  }

  override fun close() {
    tmpDir?.toFile()?.deleteRecursively()
  }
}

class PytorchAgentPlanBundle private constructor(
  val modelPtPath: Path,
  val config: FederateConfigJson,
  val builderPts: Map<String, Path>,
  private val tmpDir: Path?,
) : AutoCloseable {
  constructor(
    modelPtPath: Path,
    config: FederateConfigJson,
    builderPts: Map<String, Path> = emptyMap(),
  ) : this(modelPtPath, config, builderPts, null)

  companion object {
    private const val MODEL_PT = "model.pt"
    private const val CONFIG_JSON = "config.json"
    private const val BUILDERS_DIR = "builders/"

    suspend fun load(source: Path): PytorchAgentPlanBundle = withContext(Dispatchers.IO) {
      val targetDir = Files.createTempDirectory("agent-plan").toRealPath()
      Zip.extract(source, targetDir)
      val modelPt = targetDir.resolve(MODEL_PT)
      val config = FederateConfigJson.parse(targetDir.resolve(CONFIG_JSON))
      val buildersDir = targetDir.resolve("builders")
      val builderPts = if (buildersDir.toFile().isDirectory) {
        buildersDir.toFile().listFiles { f -> f.extension == "pt" }
          ?.associate { it.nameWithoutExtension to it.toPath() }
          ?: emptyMap()
      } else emptyMap()
      PytorchAgentPlanBundle(modelPt, config, builderPts, targetDir)
    }
  }

  val configJsonPath: Path
    get() = tmpDir?.resolve(CONFIG_JSON)
      ?: error("configJsonPath is only available after load(), not on a freshly constructed bundle")

  fun save(target: Path) {
    Zip.create(target) {
      entry(MODEL_PT, modelPtPath)
      entry(CONFIG_JSON, config.toJsonString().toByteArray())
      for ((name, ptPath) in builderPts) {
        entry("$BUILDERS_DIR$name.pt", ptPath)
      }
    }
  }

  override fun close() {
    tmpDir?.toFile()?.deleteRecursively()
  }
}
