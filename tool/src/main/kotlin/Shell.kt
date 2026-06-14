package org.jetbrains.ifed.tool

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path

object Shell {
  suspend fun run(
    cmd: List<String>,
    dir: Path? = null,
    env: Map<String, String> = emptyMap(),
    onOutput: ((String) -> Unit)? = null
  ): String = withContext(Dispatchers.IO) {
    val pb = ProcessBuilder(cmd).redirectErrorStream(true)
    dir?.let { pb.directory(it.toFile()) }
    if (env.isNotEmpty()) pb.environment().putAll(env)
    val process = pb.start()
    val builder = StringBuilder()
    process.inputStream.bufferedReader().use { reader ->
      reader.lineSequence().forEach { line ->
        builder.append(line).append("\n")
        onOutput?.invoke(line)
      }
    }

    val exitCode = process.waitFor()
    val allOutput = builder.toString()
    if (exitCode != 0) error("Command failed: ${cmd.joinToString(" ")} (exit $exitCode)\n$allOutput")
    return@withContext allOutput
  }
}
