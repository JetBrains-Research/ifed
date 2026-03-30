package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertTrue

@OptIn(ExperimentalCli::class)
@Timeout(value = 3, unit = TimeUnit.MINUTES)
class PytorchToolCommandTest {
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

  @Test
  fun `pytorch new, test, run, view`() {
    val taskDir = tmpDir.resolve("pytorch-task")
    val depsDir = createLocalDeps(tmpDir.resolve("deps"))
    ifed("task pytorch $taskDir")

    // task test runs torch.jit.script + full federate cycle (init -> prepare -> federate -> aggregate -> finalize)
    ifed("task test $taskDir")

    ifed("task run --deps-dir $depsDir $taskDir")
    val runDir = taskDir.resolve("runs").toFile().listFiles()?.first { it.isDirectory }!!
    val stateFile = runDir.listFiles()?.first { it.name.endsWith(".state") }!!
    assertTrue(stateFile.length() > 0)
  }

  @Test
  fun `pytorch server, new, data, agent, run, view`() {
    val taskDir = tmpDir.resolve("pytorch-task")
    val depsDir = createLocalDeps(tmpDir.resolve("deps"))
    val store = tmpDir.resolve("store").apply { toFile().mkdirs() }

    ifed("task pytorch $taskDir")
    val specFile = tmpDir.resolve("iris.yaml").toFile().also {
      it.writeText(
        """
        name: iris
        schema:
          sepal_length: float32
          sepal_width: float32
          petal_length: float32
          petal_width: float32
          species: int64
        values:
          - { sepal_length: 5.1, sepal_width: 3.5, petal_length: 1.4, petal_width: 0.2, species: 0 }
          - { sepal_length: 7.0, sepal_width: 3.2, petal_length: 4.7, petal_width: 1.4, species: 1 }
        """.trimIndent()
      )
    }

    ifed("data set ${specFile.absolutePath} $store")
    capture.clear()
    val server = ifed("server --deps-dir $depsDir", join = false, capture = capture).also {
      tracked(it)
      it.awaitOutput("Server running at")
    }
    val port = Regex("http://localhost:(\\d+)").find(server.output())!!.groupValues[1]
    val agent1Capture = OutputCapture()
    val agent2Capture = OutputCapture()
    ifed("agent http://localhost:$port $store", join = false, capture = agent1Capture).also {
      tracked(it)
      it.awaitOutput("Agent started", timeoutMs = 60_000)
    }
    ifed("agent http://localhost:$port $store", join = false, capture = agent2Capture).also {
      tracked(it)
      it.awaitOutput("Agent started", timeoutMs = 60_000)
    }

    ifed("task run --server http://localhost:$port $taskDir", join = false, capture = capture).also {
      it.awaitOutput("Task completed", timeoutMs = 120_000)
      it.join()
    }

    val runDir = taskDir.resolve("runs").toFile().listFiles()?.first { it.isDirectory }!!
    val stateFiles = runDir.listFiles()?.filter { it.name.endsWith(".state") } ?: emptyList()
    assertTrue(stateFiles.isNotEmpty())
    val stateFile = stateFiles.first()
    assertTrue(stateFile.length() > 0)

    ifed("task view $taskDir ${stateFile.absolutePath}").also {
      val output = it.output()
      assertTrue(output.contains("fc1.weight"), "View should contain tensor name fc1.weight")
      assertTrue(output.contains("Tensors:"), "View should contain Tensors section")
      assertTrue(output.contains("params"), "View should contain parameter counts")
      assertTrue(output.contains("F32"), "View should contain dtype")
      assertTrue(output.contains("min="), "View should contain min stat")
      assertTrue(output.contains("max="), "View should contain max stat")
      assertTrue(output.contains("mean="), "View should contain mean stat")
      assertTrue(output.contains("std="), "View should contain std stat")
    }
  }
}
