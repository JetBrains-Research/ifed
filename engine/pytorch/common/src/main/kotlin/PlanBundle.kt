package org.jetbrains.ifed.engine.pytorch.common

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.common.std.Zip
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

class PytorchServerPlanBundle private constructor(
  val serverPyPath: Path,
  private val tmpDir: Path?,
) : AutoCloseable {
  constructor(serverPyPath: Path) : this(serverPyPath, null)

  companion object {
    private const val SERVER_PY = "server.py"

    suspend fun load(source: Path): PytorchServerPlanBundle = withContext(Dispatchers.IO) {
      val targetDir = Files.createTempDirectory("server-plan").toRealPath()
      val serverPy = targetDir.resolve(SERVER_PY)
      ZipFile(source.toFile()).use { zip ->
        val entry = zip.getEntry(SERVER_PY)
          ?: throw IllegalStateException("$SERVER_PY not found in server plan: $source")
        zip.getInputStream(entry).use { input ->
          serverPy.toFile().writeBytes(input.readBytes())
        }
      }
      PytorchServerPlanBundle(serverPy, targetDir)
    }
  }

  fun save(target: Path) {
    Zip.create(target) {
      entry(SERVER_PY, serverPyPath)
    }
  }

  override fun close() {
    tmpDir?.toFile()?.deleteRecursively()
  }
}

class PytorchAgentPlanBundle private constructor(
  val modelPtPath: Path,
  val configJson: Map<String, Any?>,
  val builderPts: Map<String, Path>,
  private val tmpDir: Path?,
) : AutoCloseable {
  constructor(
    modelPtPath: Path,
    configJson: Map<String, Any?>,
    builderPts: Map<String, Path> = emptyMap(),
  ) : this(modelPtPath, configJson, builderPts, null)

  companion object {
    private const val MODEL_PT = "model.pt"
    private const val CONFIG_JSON = "config.json"
    private const val BUILDERS_DIR = "builders/"
    private val objectMapper = ObjectMapper().registerKotlinModule()

    suspend fun load(source: Path): PytorchAgentPlanBundle = withContext(Dispatchers.IO) {
      val targetDir = Files.createTempDirectory("agent-plan").toRealPath()
      Zip.extract(source, targetDir)
      val modelPt = targetDir.resolve(MODEL_PT)
      val configFile = targetDir.resolve(CONFIG_JSON)
      @Suppress("UNCHECKED_CAST")
      val configJson = objectMapper.readValue(configFile.readText(), Map::class.java) as Map<String, Any?>
      val buildersDir = targetDir.resolve("builders")
      val builderPts = if (buildersDir.toFile().isDirectory) {
        buildersDir.toFile().listFiles { f -> f.extension == "pt" }
          ?.associate { it.nameWithoutExtension to it.toPath() }
          ?: emptyMap()
      } else emptyMap()
      PytorchAgentPlanBundle(modelPt, configJson, builderPts, targetDir)
    }
  }

  val configJsonPath: Path
    get() = tmpDir?.resolve(CONFIG_JSON) ?: run {
      val tmp = Files.createTempFile("config", ".json")
      tmp.writeText(objectMapper.writeValueAsString(configJson))
      tmp
    }

  fun save(target: Path) {
    Zip.create(target) {
      entry(MODEL_PT, modelPtPath)
      entry(CONFIG_JSON, objectMapper.writeValueAsString(configJson).toByteArray())
      for ((name, ptPath) in builderPts) {
        entry("$BUILDERS_DIR$name.pt", ptPath)
      }
    }
  }

  override fun close() {
    tmpDir?.toFile()?.deleteRecursively()
  }
}
