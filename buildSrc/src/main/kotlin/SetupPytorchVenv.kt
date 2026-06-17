package buildsrc.convention

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * Creates the PyTorch test venv by syncing the engine/pytorch/python uv workspace.
 * `uv.lock` is the single source of truth for contents; `uv sync` self-heals a
 * partial venv, so there is no hand-maintained package list here. Registered once
 * in the root build and shared via `dependsOn` + the `pytorch.test.venv` property.
 */
abstract class SetupPytorchVenv : DefaultTask() {
  @get:OutputDirectory
  abstract val venvDir: DirectoryProperty

  @get:Internal
  abstract val workspaceDir: DirectoryProperty

  // Native bridge libs the editable ifed-native build hook copies into its wheel.
  @get:Internal
  abstract val bridgeLibsDir: DirectoryProperty

  // Re-sync when the resolved set changes; cheap to track (one file, not the venv).
  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val lockFile: RegularFileProperty

  @OptIn(ExperimentalPathApi::class)
  @TaskAction
  fun setup() {
    val venv = venvDir.get().asFile
    logger.lifecycle("uv sync PyTorch test venv at $venv")
    var result = uvSync(venv)
    if (result.first != 0 && venv.exists()) {
      // Stale/incompatible env (e.g. migrated from the old pip venv) — rebuild clean.
      logger.lifecycle("uv sync failed; rebuilding venv from scratch")
      venv.toPath().deleteRecursively()
      result = uvSync(venv)
    }
    if (result.first != 0) throw IllegalStateException("uv sync failed:\n${result.second}")
  }

  private fun uvSync(venv: File): Pair<Int, String> {
    val proc = ProcessBuilder(
      "uv", "sync", "--all-packages", "--frozen",
      "--project", workspaceDir.get().asFile.absolutePath,
    ).apply {
      // Explicit env: keep the venv at the contracted path and never inherit an
      // empty IFED_BRIDGE_PATH (which the native build hook would reject).
      environment()["UV_PROJECT_ENVIRONMENT"] = venv.absolutePath
      environment()["IFED_BRIDGE_PATH"] = bridgeLibsDir.get().asFile.absolutePath
      redirectErrorStream(true)
    }.start()
    val text = proc.inputStream.bufferedReader().readText()
    return proc.waitFor() to text
  }
}
