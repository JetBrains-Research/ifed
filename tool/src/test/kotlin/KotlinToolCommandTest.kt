package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertTrue

@OptIn(ExperimentalCli::class)
@Timeout(value = 3, unit = TimeUnit.MINUTES)
@Tag("slow")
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
    val planFile = taskDir.resolve("src/main/kotlin/Plan.kt").toFile().let {
      if (it.exists()) it else taskDir.resolve("Plan.kt").toFile()
    }
    planFile.writeText(planFile.readText().replace("fun init(): ServerState {", "fun init(): ServerState {\n$patch"))
  }

  @Test
  fun `kotlin gradle scaffold creates expected project layout`() {
    val taskDir = tmpDir.resolve("gradle-kotlin-task")

    ifed("task kotlin $taskDir")

    // Gradle project layout must be present
    assertTrue(Files.exists(taskDir.resolve("build.gradle.kts")), "build.gradle.kts must exist")
    assertTrue(Files.exists(taskDir.resolve("settings.gradle.kts")), "settings.gradle.kts must exist")
    assertTrue(Files.exists(taskDir.resolve("README.md")), "README.md must exist")
    assertTrue(Files.exists(taskDir.resolve("src/main/kotlin/Plan.kt")), "src/main/kotlin/Plan.kt must exist")
    assertTrue(Files.exists(taskDir.resolve("task.yaml")), "task.yaml must exist")
    assertTrue(Files.exists(taskDir.resolve("simulation.yaml")), "simulation.yaml must exist")
    assertTrue(Files.exists(taskDir.resolve("type")), "type marker file must exist")

    // settings.gradle.kts must carry the task directory name as the project name
    val settingsContent = taskDir.resolve("settings.gradle.kts").toFile().readText()
    assertTrue(
      settingsContent.contains("gradle-kotlin-task"),
      "settings.gradle.kts must contain the task name; content: $settingsContent"
    )

    // build.gradle.kts must declare the ifed task shortcuts (test, simulate)
    val buildContent = taskDir.resolve("build.gradle.kts").toFile().readText()
    assertTrue(buildContent.contains("\"ifed\""), "build.gradle.kts must register 'ifed' task; content: $buildContent")
    assertTrue(buildContent.contains("\"simulate\""), "build.gradle.kts must register 'simulate' task; content: $buildContent")

    // Plan.kt must contain the required federated plan functions
    val planContent = taskDir.resolve("src/main/kotlin/Plan.kt").toFile().readText()
    assertTrue(planContent.contains("fun init()"), "Plan.kt must define init(); content: $planContent")
    assertTrue(planContent.contains("fun prepare("), "Plan.kt must define prepare(); content: $planContent")
    assertTrue(planContent.contains("fun federate("), "Plan.kt must define federate(); content: $planContent")
    assertTrue(planContent.contains("fun aggregate("), "Plan.kt must define aggregate(); content: $planContent")
    assertTrue(planContent.contains("fun finalize("), "Plan.kt must define finalize(); content: $planContent")

    // The type marker must read KOTLIN
    val typeContent = taskDir.resolve("type").toFile().readText().trim()
    assertTrue(typeContent == "KOTLIN", "type file must contain 'KOTLIN', got '$typeContent'")

    // ifed task play must compile src/main/kotlin/ and run the test() function from the Gradle layout
    ifed("task play $taskDir").also { proc ->
      val out = proc.output()
      assertTrue(out.contains("init()"), "task play output must show init() trace; output: $out")
      assertTrue(out.contains("finalize()"), "task play output must show finalize() trace; output: $out")
    }
  }

  @Test
  fun `kotlin new, test, run`() {
    val taskDir = tmpDir.resolve("kotlin-task")

    ifed("task kotlin $taskDir")
    assertTrue(Files.exists(taskDir.resolve("src/main/kotlin/Plan.kt")))

    ifed("task play $taskDir").also {
      val out = it.output()
      assertTrue(out.contains("init()"), "task play output: $out")
      assertTrue(out.contains("finalize()"), "task play output: $out")
    }

    patchPlan(taskDir, "  println(\"#user-trace-init\")\n  println(\"plain-kotlin-trace\")")
    ifed("task run $taskDir --server simulation").also {
      val out = it.output()
      assertContains(out, "#user-trace-init", message = "#-prefixed trace must appear; output: $out")
      assertContains(out, "plain-kotlin-trace", message = "plain (no prefix) trace must appear; output: $out")
    }

    val runDir = taskDir.resolve("runs").toFile().listFiles()?.first { it.isDirectory }!!
    val stateFile = runDir.resolve("result").listFiles()?.first { it.name.endsWith(".state") }!!
    assertTrue(stateFile.length() > 0)
  }

  @Test
  fun `task run prepares the task environment before it validates`() {
    val taskDir = tmpDir.resolve("prepare-order-task")

    ifed("task kotlin $taskDir")

    val out = ifed("task run $taskDir --server simulation --plain").output()
    val preparing = out.indexOf("Preparing")
    val validating = out.indexOf("Validating")
    assertTrue(
      preparing in 0 until validating,
      "validation compiles the plan and probes the task venv, so prepare must run first; output: $out"
    )
  }

  @Test
  fun `kotlin server, new, data, agent, run`() {
    val taskDir = tmpDir.resolve("kotlin-task")
    val workDir = tmpDir.resolve("server-work")
    val store = tmpDir.resolve("store").apply { toFile().mkdirs() }

    ifed("task kotlin $taskDir")
    val specFile = tmpDir.resolve("Counts.yaml").toFile().also {
      it.writeText(
        """
        name: Counts
        schema:
          count: int32
        values:
          - count: 1
          - count: 2
        """.trimIndent()
      )
    }

    ifed("data store ${specFile.absolutePath} -s $store --force")
    capture.clear()
    val server = ifed("server --work-dir $workDir", join = false, capture = capture).also {
      tracked(it)
      // Server startup includes a cold executor-venv `uv sync`, which can take ~30s.
      it.awaitOutput("Server running at", timeoutMs = 120_000)
    }
    val port = Regex("http://localhost:(\\d+)").find(server.output())!!.groupValues[1]
    val agent1Capture = OutputCapture()
    val agent2Capture = OutputCapture()
    ifed("agent $store --server http://localhost:$port --version 252.892.409", join = false, capture = agent1Capture).also {
      tracked(it)
      it.awaitOutput("Agent started", timeoutMs = 60_000)
    }
    ifed("agent $store --server http://localhost:$port --version 252.892.409", join = false, capture = agent2Capture).also {
      tracked(it)
      it.awaitOutput("Agent started", timeoutMs = 60_000)
    }

    ifed("task run --server http://localhost:$port $taskDir --plain", join = false, capture = capture).also {
      it.awaitOutput("Result:", timeoutMs = 150_000)
      it.join()
    }

    val runDir = taskDir.resolve("runs").toFile().listFiles()?.first { it.isDirectory }!!
    val stateFiles = runDir.resolve("result").listFiles()?.filter { it.name.endsWith(".state") } ?: emptyList()
    assertTrue(stateFiles.isNotEmpty())
    val stateFile = stateFiles.first()
    assertTrue(stateFile.length() > 0)
  }

  @Test
  fun `kotlin transformer dataset - test and run`() {
    val taskDir = tmpDir.resolve("kt-transformer").also { Files.createDirectories(it) }
    val srcDir = taskDir.resolve("src/main/kotlin").also { Files.createDirectories(it) }

    srcDir.resolve("Plan.kt").toFile().writeText(
      $$"""
      data class ServerState(val total: Int)
      data class AgentState(val count: Int)
      data class InterState(val inter: Int)
      data class AggrState(val agg: Int)
      data class RawRecord(val value: Int)
      data class TransformedRecord(val doubled: Int) {
        companion object {
          fun make(record: RawRecord): TransformedRecord? =
            TransformedRecord(doubled = record.value * 2)
        }
      }

      fun init() = ServerState(0)
      fun prepare(s: ServerState) = AgentState(0) to InterState(s.total)
      fun federate(state: AgentState, data: Sequence<TransformedRecord>) =
        AgentState(state.count + data.sumOf { it.doubled })
      fun aggregate(states: Sequence<AgentState>) = AggrState(states.sumOf { it.count })
      fun finalize(a: AggrState, i: InterState) = ServerState(a.agg + i.inter)
      fun test() {
        val s = init()
        val (a, i) = prepare(s)
        val r = federate(a, sequenceOf(TransformedRecord(doubled = 10)))
        val agg = aggregate(sequenceOf(r))
        println("finalize() => ${finalize(agg, i)}")
      }
    """.trimIndent()
    )

    taskDir.resolve("simulation.yaml").toFile().writeText(
      """
      - datasets:
          - name: Raw
            schema:
              value: int32
            values:
              - value: 1
              - value: 2
      - datasets:
          - name: Raw
            schema:
              value: int32
            values:
              - value: 10
              - value: 20
      """.trimIndent()
    )

    taskDir.resolve("task.yaml").toFile().writeText("# all inferred from plan")
    taskDir.resolve("type").toFile().writeText("KOTLIN")

    ifed("task play $taskDir").also {
      assertTrue(it.output().contains("finalize()"), "test must succeed: ${it.output()}")
    }

    ifed("task run $taskDir --server simulation").also {
      val out = it.output()
      assertTrue(out.contains("[ok]") || out.contains("Result:"), "run must complete: $out")
    }

    val runDir = taskDir.resolve("runs").toFile().listFiles()?.first { it.isDirectory }!!
    val stateFile = runDir.resolve("result").listFiles()?.first { it.name.endsWith(".state") }!!
    assertTrue(stateFile.length() > 0)
  }

  @Test
  fun `kotlin generator dataset - test and run`() {
    val taskDir = tmpDir.resolve("kt-generator").also { Files.createDirectories(it) }
    val srcDir = taskDir.resolve("src/main/kotlin").also { Files.createDirectories(it) }

    srcDir.resolve("Plan.kt").toFile().writeText(
      $$"""
      data class ServerState(val total: Int)
      data class AgentState(val count: Int)
      data class InterState(val inter: Int)
      data class AggrState(val agg: Int)
      data class SyntheticRecord(val x: Int) {
        companion object {
          fun make(): SyntheticRecord? = SyntheticRecord(x = 42)
        }
      }

      fun init() = ServerState(0)
      fun prepare(s: ServerState) = AgentState(0) to InterState(s.total)
      fun federate(state: AgentState, data: Sequence<SyntheticRecord>) =
        AgentState(state.count + data.sumOf { it.x })
      fun aggregate(states: Sequence<AgentState>) = AggrState(states.sumOf { it.count })
      fun finalize(a: AggrState, i: InterState) = ServerState(a.agg + i.inter)
      fun test() {
        val s = init()
        val (a, i) = prepare(s)
        val r = federate(a, sequenceOf(SyntheticRecord.make()!!))
        val agg = aggregate(sequenceOf(r))
        println("finalize() => ${finalize(agg, i)}")
      }
    """.trimIndent()
    )

    // No physical datasets needed for generator
    taskDir.resolve("simulation.yaml").toFile().writeText(
      """
      - version: "1.0.0"
      - version: "1.0.0"
      """.trimIndent()
    )

    taskDir.resolve("task.yaml").toFile().writeText("# generator only - no datasets needed")
    taskDir.resolve("type").toFile().writeText("KOTLIN")

    ifed("task play $taskDir").also {
      assertTrue(it.output().contains("finalize()"), "test must succeed: ${it.output()}")
    }

    ifed("task run $taskDir --server simulation").also {
      val out = it.output()
      assertTrue(out.contains("[ok]") || out.contains("Result:"), "run must complete: $out")
    }

    val runDir = taskDir.resolve("runs").toFile().listFiles()?.first { it.isDirectory }!!
    val stateFile = runDir.resolve("result").listFiles()?.first { it.name.endsWith(".state") }!!
    assertTrue(stateFile.length() > 0)
  }
}
