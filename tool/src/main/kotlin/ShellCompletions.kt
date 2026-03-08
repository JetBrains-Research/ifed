package org.jetbrains.ifed.tool

import org.slf4j.LoggerFactory
import java.io.File

class ShellCompletions {
  companion object {
    private val log = LoggerFactory.getLogger(ShellCompletions::class.java)
    private const val MARKER = "# ifed shell completions"

    private val installDir = File(System.getProperty("user.home"), ".local/ifed")
    private val completionsDir = File(installDir, "completions")
  }

  enum class Shell(val resourcePath: String, val targetName: String) {
    BASH("/completions/ifed.bash", "ifed.bash"),
    ZSH("/completions/_ifed", "_ifed"),
    FISH("/completions/ifed.fish", "ifed.fish"),
  }

  fun detect(): Shell? {
    val shell = System.getenv("SHELL")?.let { File(it).name } ?: return null
    return when (shell) {
      "bash" -> Shell.BASH
      "zsh" -> Shell.ZSH
      "fish" -> Shell.FISH
      else -> null
    }
  }

  fun print(shell: Shell) {
    val script = readResource(shell) ?: error("Completion script not found: ${shell.resourcePath}")
    println(script)
  }

  fun install(shell: Shell? = null): String {
    val target = shell ?: detect() ?: return "Unsupported shell, skipped"
    completionsDir.mkdirs()

    val script = readResource(target) ?: return "Completion script not found"
    File(completionsDir, target.targetName).writeText(script)

    val rcMessage = patchRcFile(target)
    return "Installed ${target.name.lowercase()} completions${rcMessage?.let { ", $it" } ?: ""}"
  }

  private fun patchRcFile(shell: Shell): String? {
    val rcFile = getRcFile(shell) ?: return null

    if (rcFile.exists() && rcFile.readText().contains(MARKER)) {
      return "rc already configured"
    }

    rcFile.parentFile?.mkdirs()
    val line = when (shell) {
      Shell.BASH -> "source \"${completionsDir.absolutePath}/ifed.bash\""
      Shell.ZSH -> "fpath=(${completionsDir.absolutePath} \$fpath)"
      Shell.FISH -> return copyFishCompletion(shell)
    }

    rcFile.appendText("\n$MARKER\n$line\n")
    return "updated ${rcFile.name}"
  }

  private fun copyFishCompletion(shell: Shell): String? {
    val fishDir = File(System.getProperty("user.home"), ".config/fish/completions")
    fishDir.mkdirs()
    val target = File(fishDir, "ifed.fish")
    val source = File(completionsDir, shell.targetName)
    source.copyTo(target, overwrite = true)
    return "copied to ${fishDir.path}"
  }

  private fun getRcFile(shell: Shell): File? {
    val home = System.getProperty("user.home")
    return when (shell) {
      Shell.BASH -> {
        val profile = File(home, ".bash_profile")
        if (profile.exists()) profile else File(home, ".bashrc")
      }
      Shell.ZSH -> File(home, ".zshrc")
      Shell.FISH -> null
    }
  }

  private fun readResource(shell: Shell): String? =
    javaClass.getResourceAsStream(shell.resourcePath)?.bufferedReader()?.readText()
}
