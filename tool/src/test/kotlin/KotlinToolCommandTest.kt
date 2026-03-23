package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertTrue

@OptIn(ExperimentalCli::class)
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class KotlinToolCommandTest {
  @TempDir
  lateinit var tmpDir: Path

  private val capture = OutputCapture()
  private val processes = mutableListOf<IFedProcess>()

  private fun tracked(p: IFedProcess): IFedProcess {
    processes.add(p)
    return p
  }

  @AfterEach
  fun tearDown() {
    processes.reversed().forEach { it.close() }
    processes.clear()
    capture.close()
  }

  private fun patchPlan(taskDir: Path, patch: String) {
    taskDir.resolve("Plan.kt").toFile().also {
      it.writeText(it.readText().replace("fun init(): ServerState {", "fun init(): ServerState {\n$patch"))
    }
  }

  @Test
  fun `kotlin new, test, run, view`() {
    val taskDir = tmpDir.resolve("kotlin-task")

    ifed("task kotlin $taskDir")
    assertTrue(Files.exists(taskDir.resolve("Plan.kt")))

    ifed("task test $taskDir").also {
      val out = it.output()
      assertTrue(out.contains("init()"), "task test output: $out")
      assertTrue(out.contains("finalize()"), "task test output: $out")
    }

    patchPlan(taskDir, "  println(\"#user-trace-init\")")
    ifed("task run $taskDir").also {
      assertTrue(it.output().contains("#user-trace-init"))
    }

    val runDir = taskDir.resolve("runs").toFile().listFiles()?.first { it.isDirectory }!!
    val stateFile = runDir.listFiles()?.first { it.name.endsWith(".state") }!!
    assertTrue(stateFile.length() > 0)

    ifed("task view $taskDir ${stateFile.absolutePath}").also {
      assertTrue(it.output().contains("totalCount"))
    }
  }

  @Test
  fun `kotlin server, new, data, agent, run, view`() {
    val taskDir = tmpDir.resolve("kotlin-task")
    val workDir = tmpDir.resolve("server-work")
    val store = tmpDir.resolve("store").apply { toFile().mkdirs() }

    ifed("task kotlin $taskDir")
    val specFile = tmpDir.resolve("selfTest.yaml").toFile().also {
      it.writeText(
        """
        name: selfTest
        schema:
          count: int32
        values:
          - count: 1
          - count: 2
        """.trimIndent()
      )
    }

    ifed("data set ${specFile.absolutePath} $store")
    capture.clear()
    val server = ifed("server --work-dir $workDir", join = false, capture = capture).also {
      tracked(it)
      it.awaitOutput("Server running at")
    }
    val port = Regex("http://localhost:(\\d+)").find(server.output())!!.groupValues[1]
    ifed("agent http://localhost:$port $store --version 252.892.409", join = false, capture = capture).also {
      tracked(it)
      it.awaitOutput("Agent started")
    }
    ifed("agent http://localhost:$port $store --version 252.892.409", join = false, capture = capture).also {
      tracked(it)
      it.awaitOutput("Agent started")
    }

    ifed("task run --server http://localhost:$port $taskDir", join = false, capture = capture).also {
      it.awaitOutput("Task completed", timeoutMs = 60_000)
      it.join()
    }

    val runDir = taskDir.resolve("runs").toFile().listFiles()?.first { it.isDirectory }!!
    val stateFiles = runDir.listFiles()?.filter { it.name.endsWith(".state") } ?: emptyList()
    assertTrue(stateFiles.isNotEmpty())
    val stateFile = stateFiles.first()
    assertTrue(stateFile.length() > 0)

    ifed("task view $taskDir ${stateFile.absolutePath}").also { assertTrue(it.output().contains("totalCount")) }
  }
}
