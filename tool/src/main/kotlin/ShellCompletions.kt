package org.jetbrains.ifed.tool

import org.slf4j.LoggerFactory
import java.io.File
import java.util.jar.JarFile

class ShellCompletions {
  companion object {
    private val log = LoggerFactory.getLogger(ShellCompletions::class.java)
    private const val MARKER_BEGIN = "# ifed shell completions"
    private const val MARKER_END = "# ifed shell completions end"

    private val installDir = File(System.getProperty("user.home"), ".local/ifed")
    private val completionsDir = File(installDir, "completions")

    private fun bashBlock(): String {
      val src = "\$HOME/.local/ifed/completions/ifed.bash"
      return """
        |$MARKER_BEGIN
        |source "$src"
        |ifed() {
        |  command ifed "${'$'}@"
        |  local rc=${'$'}?
        |  if [ "${'$'}1" = "upgrade" ] && [ ${'$'}rc -eq 0 ]; then
        |    source "$src"
        |  fi
        |  return ${'$'}rc
        |}
        |$MARKER_END
      """.trimMargin()
    }

    private fun zshBlock(): String {
      val dir = "\$HOME/.local/ifed/completions"
      return """
        |$MARKER_BEGIN
        |fpath=($dir ${'$'}fpath)
        |ifed() {
        |  command ifed "${'$'}@"
        |  local rc=${'$'}?
        |  if [ "${'$'}1" = "upgrade" ] && [ ${'$'}rc -eq 0 ]; then
        |    unfunction _ifed 2>/dev/null
        |    autoload -Uz _ifed
        |  fi
        |  return ${'$'}rc
        |}
        |$MARKER_END
      """.trimMargin()
    }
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

  /**
   * Install shell completions. When [sourceJar] is provided, the completion
   * script is read from that JAR file on disk — used during `ifed upgrade`
   * to read from the newly-installed JAR rather than the running JVM's
   * classpath (which still holds the old JAR loaded at process start).
   */
  fun install(shell: Shell? = null, sourceJar: File? = null): String {
    val target = shell ?: detect() ?: return "Unsupported shell, skipped"
    completionsDir.mkdirs()

    val script = (sourceJar?.let { readFromJar(it, target) } ?: readResource(target))
      ?: return "Completion script not found"
    File(completionsDir, target.targetName).writeText(script)

    val rcMessage = patchRcFile(target)
    return "Installed ${target.name.lowercase()} completions${rcMessage?.let { ", $it" } ?: ""}"
  }

  private fun readFromJar(jar: File, shell: Shell): String? {
    if (!jar.exists()) return null
    val entryName = shell.resourcePath.removePrefix("/")
    return JarFile(jar).use { jf ->
      val entry = jf.getJarEntry(entryName) ?: return null
      jf.getInputStream(entry).bufferedReader().readText()
    }
  }

  private fun patchRcFile(shell: Shell): String? {
    val rcFile = getRcFile(shell) ?: return null
    val newBlock = when (shell) {
      Shell.BASH -> bashBlock()
      Shell.ZSH -> zshBlock()
      Shell.FISH -> return copyFishCompletion(shell)
    }

    rcFile.parentFile?.mkdirs()
    val existing = if (rcFile.exists()) rcFile.readText() else ""
    val updated = replaceOrAppendBlock(existing, newBlock)
    if (updated == existing) return "rc already up to date"
    rcFile.writeText(updated)
    return if (existing.isEmpty()) "updated ${rcFile.name}" else "refreshed ${rcFile.name}"
  }

  // Replace the existing ifed completions block (delimited by MARKER_BEGIN /
  // MARKER_END) with the new block. If only the legacy single-line marker is
  // present (no end marker), strip the marker plus the line right after it
  // (the old `source` / `fpath=` line) before appending. If no marker at all,
  // append the new block at the end.
  private fun replaceOrAppendBlock(existing: String, newBlock: String): String {
    val beginIdx = existing.indexOf(MARKER_BEGIN)
    if (beginIdx < 0) {
      val sep = if (existing.isEmpty() || existing.endsWith("\n")) "" else "\n"
      return existing + sep + "\n" + newBlock + "\n"
    }
    val endMarkerIdx = existing.indexOf(MARKER_END, startIndex = beginIdx)
    val blockEndExclusive = if (endMarkerIdx >= 0) {
      val afterEnd = existing.indexOf('\n', endMarkerIdx)
      if (afterEnd < 0) existing.length else afterEnd + 1
    } else {
      // Legacy single-line block: marker + one source/fpath line. Remove both.
      val firstNl = existing.indexOf('\n', beginIdx)
      if (firstNl < 0) existing.length else {
        val secondNl = existing.indexOf('\n', firstNl + 1)
        if (secondNl < 0) existing.length else secondNl + 1
      }
    }
    val before = existing.substring(0, beginIdx).trimEnd('\n')
    val after = existing.substring(blockEndExclusive)
    val sep = if (before.isEmpty()) "" else "\n\n"
    return before + sep + newBlock + (if (after.isEmpty() || after.startsWith("\n")) "\n" else "\n\n") + after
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
