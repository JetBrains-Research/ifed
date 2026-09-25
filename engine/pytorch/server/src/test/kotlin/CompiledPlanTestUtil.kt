package org.jetbrains.ifed.engine.pytorch.server

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.name

/**
 * Builds a server plan the way the compiler does, so tests exercise a real
 * artifact: the pickled callbacks bundle plus the state codec, and the initial
 * server state the task would submit as its sourceState.
 */
object CompiledPlan {

  data class Artifacts(val planZip: Path, val initState: Path)

  fun compile(venvDir: Path, workDir: Path, files: Map<String, String>): Artifacts {
    val srcDir = Files.createDirectories(workDir.resolve("plan-src"))
    for ((name, content) in files) {
      Files.writeString(srcDir.resolve(name), content)
    }
    val buildDir = workDir.resolve("plan-build")

    val python = venvDir.resolve("bin/python").toString()
    val process = ProcessBuilder(
      python, "-m", "ifed.compiler", srcDir.toString(), buildDir.toString(),
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    check(process.waitFor() == 0) { "plan compilation failed:\n$output" }

    val planZip = workDir.resolve("plan.pt")
    ZipOutputStream(Files.newOutputStream(planZip)).use { zos ->
      Files.list(buildDir.resolve("server")).use { entries ->
        for (entry in entries) {
          if (!Files.isRegularFile(entry)) continue
          zos.putNextEntry(ZipEntry(entry.name))
          Files.newInputStream(entry).use { it.copyTo(zos) }
          zos.closeEntry()
        }
      }
    }
    return Artifacts(planZip, buildDir.resolve("init_state.pt"))
  }

  /** The server never computes init state; a task submits it. */
  fun seedServerState(artifacts: Artifacts, serverStatePath: Path): Path {
    Files.copy(artifacts.initState, serverStatePath)
    return serverStatePath
  }

  // Simulate a contribution that returns the prepared parameters without training.
  fun echoAgentParameters(venvDir: Path, input: Path): Path {
    val result = input.resolveSibling("${input.fileName}.result")
    val script = """
      import sys, torch
      from ifed.phases import load_state
      from ifed._wire import IFED_MAGIC, write_blob

      params, _ = load_state(sys.argv[1])
      write_blob(sys.argv[2], IFED_MAGIC, torch._C._pickle_save((params, {"_": 0.0})))
    """.trimIndent()
    val process = ProcessBuilder(
      venvDir.resolve("bin/python").toString(), "-c", script, input.toString(), result.toString(),
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    check(process.waitFor() == 0) { "agent contribution creation failed:\n$output" }
    return result
  }
}
