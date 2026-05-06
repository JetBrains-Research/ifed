package org.jetbrains.ifed.tool

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import java.io.File

internal fun printIdeHints(taskType: ExecutionEngineType, taskName: String) {
  val cmds = detectIdeCommands(taskType, taskName)
  if (cmds.isNotEmpty()) {
    println("\nOpen in IDE:")
    for (cmd in cmds) println("   $cmd")
  }
}

/**
 * Returns IDE-launch commands the user might want to run for a freshly created
 * or freshly-initialized task. Each entry is a ready-to-paste shell command.
 *
 * Detection is best-effort: a missing IDE simply yields no entry; we never throw.
 */
internal fun detectIdeCommands(taskType: ExecutionEngineType, taskName: String): List<String> {
  val commands = mutableListOf<String>()
  val isMacOs = System.getProperty("os.name").lowercase().contains("mac")

  when (taskType) {
    ExecutionEngineType.PYTORCH -> {
      detectPyCharm(isMacOs, taskName)?.let { commands.add(it) }
      detectCursor(isMacOs, taskName)?.let { commands.add(it) }
      detectVsCode(taskName)?.let { commands.add(it) }
    }

    ExecutionEngineType.KOTLIN -> {
      detectIntelliJ(isMacOs, taskName)?.let { commands.add(it) }
      detectCursor(isMacOs, taskName)?.let { commands.add(it) }
      detectVsCode(taskName)?.let { commands.add(it) }
    }

    else -> {}
  }
  return commands
}

private fun detectPyCharm(isMacOs: Boolean, taskName: String): String? {
  if (isMacOs) {
    val apps = findMacApps("PyCharm")
    if (apps.isNotEmpty()) return "pycharm $taskName"
  }
  if (isInPath("pycharm")) return "pycharm $taskName"
  return null
}

private fun detectIntelliJ(isMacOs: Boolean, taskName: String): String? {
  if (isMacOs) {
    val apps = findMacApps("IntelliJ IDEA")
    if (apps.isNotEmpty()) return "idea $taskName"
  }
  if (isInPath("idea")) return "idea $taskName"
  return null
}

private fun detectCursor(isMacOs: Boolean, taskName: String): String? {
  if (isMacOs && File("/Applications/Cursor.app").exists()) return "cursor $taskName"
  if (isInPath("cursor")) return "cursor $taskName"
  return null
}

private fun detectVsCode(taskName: String): String? {
  if (isInPath("code")) return "code $taskName"
  return null
}

private fun findMacApps(prefix: String): List<File> {
  val dirs = listOf(File("/Applications"), File(System.getProperty("user.home"), "Applications"))
  return dirs.flatMap { dir ->
    dir.listFiles { f -> f.name.startsWith(prefix) && f.name.endsWith(".app") }?.toList() ?: emptyList()
  }
}

private fun isInPath(command: String): Boolean {
  return try {
    val process = ProcessBuilder("which", command)
      .redirectErrorStream(true)
      .start()
    process.inputStream.bufferedReader().readText()
    process.waitFor() == 0
  } catch (_: Exception) {
    false
  }
}
