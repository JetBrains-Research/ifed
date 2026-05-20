package org.jetbrains.ifed.tool

import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.engine.pytorch.common.Pyproject
import org.jetbrains.ifed.engine.pytorch.common.PytorchPaths
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.readText
import kotlin.io.path.writeText

object PytorchVenvCache {
  private val log = LoggerFactory.getLogger(PytorchVenvCache::class.java)

  fun ensureCache(serverAlias: String, serverUrl: String) {
    val cacheDir = PytorchPaths.cacheVenv(serverAlias)
    val sourceFile = cacheDir.resolve(".source")
    val python = cacheDir.resolve("bin/python")

    val needsReinstall = when {
      !python.exists() -> true
      !sourceFile.exists() -> true
      sourceFile.readText().trim() != serverUrl -> true
      else -> false
    }

    if (needsReinstall) {
      reinstallCache(cacheDir, sourceFile, serverUrl, serverAlias)
      println("PyTorch cache venv '$serverAlias': installed.")
    } else {
      refreshIfedFiles(python.toString(), cacheDir)
      log.debug("PyTorch cache venv '{}': up to date.", serverAlias)
    }
  }

  fun ensureTaskVenv(
    taskDir: Path,
    cacheVenvPath: Path,
    pyprojectContent: String,
    catalog: Map<String, String>,
  ) {
    val target = taskDir.resolve(".venv")

    if (target.isSymbolicLink()) {
      Files.delete(target)
    } else if (target.exists()) {
      target.toFile().deleteRecursively()
    }

    val cachePython = cacheVenvPath.resolve("bin/python").toString()
    runOrFail(cachePython, "-m", "venv", target.toString())

    // Add cache venv's site-packages to task venv's search path via .pth file
    val cacheSitePackages = findSitePackages(cachePython)
    val taskSitePackages = findSitePackages(target.resolve("bin/python").toString())
    Path.of(taskSitePackages).resolve("_ifed_cache.pth").writeText(cacheSitePackages + "\n")

    val parsed = Pyproject.parse(pyprojectContent, catalog)
    if (parsed.extras.isNotEmpty()) {
      val taskPython = target.resolve("bin/python").toString()
      val specs = parsed.extras.map { it.raw }
      val installArgs = mutableListOf(
        taskPython, "-m", "pip", "install",
        "--no-deps", "--only-binary", ":all:", "--",
      )
      installArgs.addAll(specs)
      runOrFail(*installArgs.toTypedArray())
    }

    refreshIfedFiles(target.resolve("bin/python").toString(), target)
  }

  fun ensureToolVenv(cacheVenvPath: Path) {
    val toolDir = PytorchPaths.toolVenv()
    val python = toolDir.resolve("bin/python")

    if (python.exists()) {
      refreshIfedFiles(python.toString(), toolDir)
      return
    }

    toolDir.createDirectories()
    val cachePython = cacheVenvPath.resolve("bin/python").toString()
    runOrFail(cachePython, "-m", "venv", toolDir.toString())

    val cacheSitePackages = findSitePackages(cachePython)
    val toolSitePackages = findSitePackages(python.toString())
    Path.of(toolSitePackages).resolve("_ifed_cache.pth").writeText(cacheSitePackages + "\n")

    val toolReqs = PytorchVenvCache::class.java.classLoader.getResourceAsStream("tool-requirements.txt")
      ?.bufferedReader()?.readText()?.lines()?.filter { it.isNotBlank() }
      ?: emptyList()
    if (toolReqs.isNotEmpty()) {
      val installArgs = mutableListOf(python.toString(), "-m", "pip", "install", "--") + toolReqs
      runOrFail(*installArgs.toTypedArray())
    }

    refreshIfedFiles(python.toString(), toolDir)
    println("PyTorch tool venv ready.")
  }

  private fun reinstallCache(cacheDir: Path, sourceFile: Path, serverUrl: String, serverAlias: String) {
    if (cacheDir.exists()) {
      println("Removing existing cache venv at $cacheDir ...")
      cacheDir.toFile().deleteRecursively()
    }
    cacheDir.createDirectories()
    println("Creating Python environment at $cacheDir ...")
    runOrFail("python3", "-m", "venv", cacheDir.toString())
    val python = cacheDir.resolve("bin/python").toString()

    val catalog = runBlocking { fetchAuthenticatedCatalog(serverUrl) }
    val thirdParty = catalog.pytorch.filterKeys { !it.startsWith("ifed-pytorch-") }
    if (thirdParty.isEmpty()) {
      log.warn("Catalog from {} has no pytorch entries; cache venv left empty.", serverUrl)
    } else {
      val tmpDir = Files.createTempDirectory("ifed-wheels-")
      try {
        val pinned = thirdParty.map { (name, version) -> "$name${pipSpec(version)}" }
        println("Downloading wheels for ${pinned.size} package(s) into $tmpDir ...")
        for (spec in pinned) {
          runOrFail(
            python, "-m", "pip", "download",
            "--dest", tmpDir.toString(),
            "--extra-index-url", "https://download.pytorch.org/whl/cpu",
            "--", spec,
          )
        }
        println("Installing dependencies: ${pinned.joinToString()}")
        val installArgs = mutableListOf(
          python, "-m", "pip", "install",
          "--no-index", "--find-links", tmpDir.toString(), "--",
        )
        installArgs.addAll(pinned)
        runOrFail(*installArgs.toTypedArray())
      } finally {
        tmpDir.toFile().deleteRecursively()
      }
    }

    cacheDir.resolve("pip.conf").writeText(
      """
      [global]
      no-index = true
      """.trimIndent() + "\n"
    )

    refreshIfedFiles(python, cacheDir)
    sourceFile.writeText(serverUrl)
  }

  private val IFED_PYPI_URL = System.getenv("IFED_PYPI_URL")
    ?: "https://packages.jetbrains.team/pypi/p/fed/python/simple/"

  private val IFED_SDK_VERSION: String by lazy {
    requireNotNull(
      PytorchVenvCache::class.java.getResourceAsStream("/ifed-sdk-version.txt")
        ?.bufferedReader()?.readText()?.trim()
    ) { "ifed-sdk-version.txt not found on classpath" }
  }

  private val IFED_PACKAGES = listOf(
    "ifed-pytorch-sdk",
    "ifed-pytorch-compiler",
    "ifed-pytorch-server-runtime",
    "ifed-pytorch-agent-runtime",
    "ifed-pytorch-player",
  )

  internal fun refreshIfedFiles(python: String, venvDir: Path) {
    val specs = IFED_PACKAGES.map { "$it==$IFED_SDK_VERSION" }
    val localSource = System.getenv("IFED_PYTHON_PACKAGES")
    val pipEnv = mapOf("PIP_NO_INDEX" to "false")

    val stampFile = venvDir.resolve(".ifed-sdk-version")
    val installed = if (stampFile.exists()) stampFile.readText().trim() else ""
    val needsInstall = installed != IFED_SDK_VERSION

    if (!needsInstall) return

    if (localSource != null) {
      val srcDir = Path.of(localSource)
      val localDirs = listOf("sdk", "compiler", "runtime/server", "runtime/agent", "player")
      for (dir in localDirs) {
        val pkg = srcDir.resolve(dir)
        if (pkg.resolve("pyproject.toml").toFile().exists()) {
          runOrFail(python, "-m", "pip", "install", "--no-deps", "-q", pkg.toString(), env = pipEnv)
        }
      }
    } else {
      val installArgs = mutableListOf(
        "uv", "pip", "install", "--python", python,
        "--no-deps", "--reinstall", "-q",
        "--extra-index-url", IFED_PYPI_URL, "--",
      )
      installArgs.addAll(specs)
      runOrFail(*installArgs.toTypedArray())
    }
    stampFile.writeText(IFED_SDK_VERSION)
  }

  private fun findSitePackages(python: String): String =
    runOrFail(python, "-c", "import site; print(site.getsitepackages()[0])").trim()

  private fun runOrFail(vararg cmd: String, env: Map<String, String> = emptyMap()): String {
    val pb = ProcessBuilder(*cmd).redirectErrorStream(true)
    if (env.isNotEmpty()) pb.environment().putAll(env)
    val p = pb.start()
    val output = p.inputStream.bufferedReader().readText()
    if (p.waitFor() != 0) error("Command failed: ${cmd.first()} (exit ${p.exitValue()})\n$output")
    log.debug("{} output: {}", cmd[0], output)
    return output
  }
}

internal fun pipSpec(catalogVersion: String): String {
  val major = catalogVersion.substringBefore('.').toIntOrNull()
    ?: error("Invalid version (expected leading numeric major): $catalogVersion")
  return ">=$catalogVersion,<${major + 1}.0.0"
}

internal fun compareVersions(a: String, b: String): Int {
  val ap = a.split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
  val bp = b.split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
  for (i in 0 until maxOf(ap.size, bp.size)) {
    val av = ap.getOrElse(i) { 0 }
    val bv = bp.getOrElse(i) { 0 }
    if (av != bv) return av.compareTo(bv)
  }
  return 0
}
