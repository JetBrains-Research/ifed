package org.jetbrains.ifed.engine.pytorch.common

import com.fasterxml.jackson.databind.JsonNode
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.common.serialize.jsonMapper
import org.jetbrains.ifed.common.std.Zip
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

/** Thrown when a plan bundle fails its envelope/schema/version gate; classified INVALID_CONFIG. */
class InvalidPytorchConfig(message: String) : IllegalArgumentException(message)

class PytorchServerPlanBundle private constructor(
  private val serverPaths: List<Path>,
  val pyprojectFile: Path,
  private val tmpDir: Path?,
) : AutoCloseable {
  constructor(
    serverPaths: List<Path>,
    pyprojectPath: Path,
  ) : this(serverPaths, pyprojectPath, null)

  val serverDir: Path get() = tmpDir ?: error("serverDir is only available after load()")

  companion object {
    private const val PYPROJECT_TOML = "pyproject.toml"
    private const val ENV_PREFIX = "env/"
    private const val ENV_PYPROJECT_TOML = "$ENV_PREFIX$PYPROJECT_TOML"
    private const val PY_EXT = "py"

    // Single source of bundle-exclusion rules, applied at every path depth.
    private fun isIgnoredDir(name: String) = name == "__pycache__" || name.endsWith(".egg-info")
    private fun isIgnoredFile(name: String) = name.endsWith(".pyc")

    suspend fun load(source: Path): PytorchServerPlanBundle =
      load(source, Files.createTempDirectory("server-plan").toRealPath())

    suspend fun load(source: Path, scratchDir: Path): PytorchServerPlanBundle = withContext(Dispatchers.IO) {
      val targetDir = scratchDir.normalize()
      val pyproject = targetDir.resolve(PYPROJECT_TOML)
      ZipFile(source.toFile()).use { zip ->
        val pyprojectEntry = zip.getEntry(ENV_PYPROJECT_TOML) ?: zip.getEntry(PYPROJECT_TOML)
          ?: throw IllegalStateException("pyproject.toml not found in server plan: $source. Upgrade your ifed CLI and re-run.")
        zip.getInputStream(pyprojectEntry).use { input ->
          pyproject.toFile().writeBytes(input.readBytes())
        }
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
        }
      }
      PytorchServerPlanBundle(emptyList(), pyproject, targetDir)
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
          require(name.endsWith(".$PY_EXT")) {
            "Server file '$p' must be a .py file or a package directory."
          }
          entry(name, p)
        }
      }
      entry(ENV_PYPROJECT_TOML, pyprojectFile)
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

  val config: FederateConfigJson by lazy { FederateConfigJson.parse(String(configBytes)) }

  /** Single validation authority: schema-validate config.json, then gate on contract_major. */
  fun validate() {
    val node: JsonNode = schemaMapper.readTree(configBytes)
    val errors = configSchema.validate(node)
    if (errors.isNotEmpty()) {
      throw InvalidPytorchConfig(
        "config.json failed schema validation: " + errors.joinToString("; ") { it.message },
      )
    }
    val major = if (node.hasNonNull("contract_major")) node.get("contract_major").asInt() else null
    if (major != ContractVersion.MAJOR) {
      throw InvalidPytorchConfig(
        "config.json contract_major=$major but agent contract MAJOR=${ContractVersion.MAJOR}",
      )
    }
  }

  companion object {
    private const val MODEL_PT = "model.pt"
    private const val CONFIG_JSON = "config.json"
    private const val SCHEMA_RESOURCE = "/contract/config.schema.json"
    private val schemaMapper = jsonMapper()
    private val configSchema: JsonSchema by lazy {
      val stream = PytorchAgentPlanBundle::class.java.getResourceAsStream(SCHEMA_RESOURCE)
        ?: error("bundled config schema not found on classpath: $SCHEMA_RESOURCE")
      stream.use { JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(it) }
    }

    suspend fun load(source: Path): PytorchAgentPlanBundle = withContext(Dispatchers.IO) {
      val targetDir = Files.createTempDirectory("agent-plan").toRealPath()
      Zip.extract(source, targetDir)
      val modelPt = targetDir.resolve(MODEL_PT)
      if (!Files.exists(modelPt)) throw InvalidPytorchConfig("plan bundle missing model.pt: $source")
      val config = targetDir.resolve(CONFIG_JSON)
      if (!Files.exists(config)) throw InvalidPytorchConfig("plan bundle missing config.json: $source")
      val configBytes = Files.readAllBytes(config)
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
