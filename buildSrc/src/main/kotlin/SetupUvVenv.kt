package buildsrc.convention

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileTree
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

// Creates a uv test venv by syncing a uv project/workspace; uv.lock is the single source of truth.
abstract class SetupUvVenv : DefaultTask() {
  @get:OutputDirectory
  abstract val venvDir: DirectoryProperty

  @get:Internal
  abstract val workspaceDir: DirectoryProperty

  // Re-sync when the resolved set changes; cheap to track (one file, not the venv).
  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val lockFile: RegularFileProperty

  // uv installs workspace members as copies rather than editable, so editing a member's
  // source leaves the venv stale unless those sources are inputs too.
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  val memberSources: FileTree
    get() = workspaceDir.get().asFileTree.matching {
      include("**/*.py", "**/*.pyi", "**/pyproject.toml", "**/VERSION", "VERSION")
      // dist/ holds built wheels, which another task declares as its output.
      exclude("**/.venv/**", "**/build/**", "**/__pycache__/**", "**/*.egg-info/**", "**/dist/**")
    }

  @get:Input
  abstract val allPackages: Property<Boolean>

  @get:Input
  abstract val localPackages: ListProperty<String>

  @get:Input
  abstract val extraEnv: MapProperty<String, String>

  init {
    allPackages.convention(false)
    localPackages.convention(emptyList())
  }

  @OptIn(ExperimentalPathApi::class)
  @TaskAction
  fun setup() {
    val venv = venvDir.get().asFile
    logger.lifecycle("uv sync test venv at $venv")
    var result = uvSync(venv)
    if (result.first != 0 && venv.exists()) {
      // Stale/incompatible env (e.g. migrated from the old pip venv) — rebuild clean.
      logger.lifecycle("uv sync failed; rebuilding venv from scratch")
      venv.toPath().deleteRecursively()
      result = uvSync(venv)
    }
    if (result.first != 0) throw IllegalStateException("uv sync failed:\n${result.second}")
    val packages = localPackages.get()
    if (packages.isNotEmpty()) {
      val installed = runUv(
        listOf("uv", "pip", "install", "--python", venv.resolve("bin/python").absolutePath,
          "--no-deps", "--no-cache", "--reinstall") +
          packages.map { workspaceDir.get().asFile.resolve(it).absolutePath },
        venv,
      )
      if (installed.first != 0) throw IllegalStateException("local package installation failed:\n${installed.second}")
    }
  }

  private fun uvSync(venv: File): Pair<Int, String> {
    val args = listOf("uv", "sync") +
      (if (allPackages.get()) listOf("--all-packages") else emptyList()) +
      listOf("--frozen", "--project", workspaceDir.get().asFile.absolutePath)
    return runUv(args, venv)
  }

  private fun runUv(args: List<String>, venv: File): Pair<Int, String> {
    val proc = ProcessBuilder(args).apply {
      // Keep the venv at the contracted path regardless of the ambient environment.
      environment()["UV_PROJECT_ENVIRONMENT"] = venv.absolutePath
      extraEnv.get().forEach { (k, v) -> environment()[k] = v }
      redirectErrorStream(true)
    }.start()
    val text = proc.inputStream.bufferedReader().readText()
    return proc.waitFor() to text
  }
}
