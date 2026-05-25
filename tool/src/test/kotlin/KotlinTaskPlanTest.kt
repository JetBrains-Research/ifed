package org.jetbrains.ifed.tool

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertTrue

class KotlinTaskPlanTest {

  @TempDir
  lateinit var tmpDir: Path

  private val minimalPlan = """
    data class ServerState(val totalCount: Int)
    data class AgentState(val localCount: Int)
    data class InterState(val interCount: Int)
    data class AggrState(val aggCount: Int)
    data class DataRecord(val count: Int)
    fun init(): ServerState = ServerState(0)
    fun prepare(s: ServerState): Pair<AgentState, InterState> = AgentState(0) to InterState(0)
    fun federate(s: AgentState, data: Sequence<DataRecord>): AgentState = s
    fun aggregate(states: Sequence<AgentState>): AggrState = AggrState(0)
    fun finalize(a: AggrState, i: InterState): ServerState = ServerState(a.aggCount)
    fun test() { println("test ok") }
  """.trimIndent()

  // --- Gradle layout: src/main/kotlin/ ---

  @Test
  fun `compileJar succeeds when kt files are in src main kotlin directory`() = runTest {
    val taskDir = tmpDir.resolve("gradle-task").also { Files.createDirectories(it) }
    val srcDir = taskDir.resolve("src/main/kotlin").also { Files.createDirectories(it) }
    srcDir.resolve("Plan.kt").toFile().writeText(minimalPlan)

    val plan = KotlinTaskPlan(taskDir, tmpDir.resolve("out").also { Files.createDirectories(it) })
    val artifacts = plan.compile()
    assertTrue(Files.exists(artifacts.serverPlan), "Compiled JAR should exist")
    assertTrue(artifacts.serverPlan.toFile().length() > 0, "Compiled JAR should not be empty")
  }

  @Test
  fun `compileJar returns a jar file when kt files are in src main kotlin directory`() = runTest {
    val taskDir = tmpDir.resolve("gradle-task2").also { Files.createDirectories(it) }
    val srcDir = taskDir.resolve("src/main/kotlin").also { Files.createDirectories(it) }
    srcDir.resolve("Plan.kt").toFile().writeText(minimalPlan)

    val plan = KotlinTaskPlan(taskDir, tmpDir.resolve("out2").also { Files.createDirectories(it) })
    val artifacts = plan.compile()
    assertTrue(artifacts.serverPlan.fileName.toString().endsWith(".jar"),
      "Output file should have .jar extension")
  }

  // --- Legacy (backward-compat) layout: kt files in task root ---

  @Test
  fun `compileJar succeeds when kt files are in root directory (backward compat)`() = runTest {
    val taskDir = tmpDir.resolve("legacy-task").also { Files.createDirectories(it) }
    taskDir.resolve("Plan.kt").toFile().writeText(minimalPlan)
    // Explicitly no src/main/kotlin directory

    val plan = KotlinTaskPlan(taskDir, tmpDir.resolve("out3").also { Files.createDirectories(it) })
    val artifacts = plan.compile()
    assertTrue(Files.exists(artifacts.serverPlan), "Compiled JAR from root layout should exist")
    assertTrue(artifacts.serverPlan.toFile().length() > 0, "Compiled JAR should not be empty")
  }

  @Test
  fun `compileJar prefers src main kotlin over root when both contain kt files`() = runTest {
    val taskDir = tmpDir.resolve("mixed-task").also { Files.createDirectories(it) }
    // Root-level .kt file with a syntax error to ensure it's NOT used
    taskDir.resolve("BadPlan.kt").toFile().writeText("this is not valid kotlin !!!")
    val srcDir = taskDir.resolve("src/main/kotlin").also { Files.createDirectories(it) }
    srcDir.resolve("Plan.kt").toFile().writeText(minimalPlan)

    val plan = KotlinTaskPlan(taskDir, tmpDir.resolve("out4").also { Files.createDirectories(it) })
    // Should succeed using src/main/kotlin, ignoring the broken root-level file
    val artifacts = plan.compile()
    assertTrue(Files.exists(artifacts.serverPlan))
  }

  // --- Error cases ---

  @Test
  fun `compileJar fails when there are no kt files in task directory`() = runTest {
    val taskDir = tmpDir.resolve("empty-task").also { Files.createDirectories(it) }
    // No .kt files anywhere

    val plan = KotlinTaskPlan(taskDir, tmpDir.resolve("out5").also { Files.createDirectories(it) })
    val result = runCatching { plan.compile() }
    assertTrue(result.isFailure, "serialize() should fail when no .kt files exist")
  }

  @Test
  fun `compileJar fails with invalid kotlin source`() = runTest {
    val taskDir = tmpDir.resolve("bad-task").also { Files.createDirectories(it) }
    taskDir.resolve("Plan.kt").toFile().writeText("this is not valid kotlin code !!!")

    val plan = KotlinTaskPlan(taskDir, tmpDir.resolve("out6").also { Files.createDirectories(it) })
    val result = runCatching { plan.compile() }
    assertTrue(result.isFailure, "serialize() should fail with invalid Kotlin source")
  }

  // --- template() creates correct structure ---

  @Test
  fun `template creates Plan kt in src main kotlin`() {
    val taskDir = tmpDir.resolve("template-task").also { Files.createDirectories(it) }
    val plan = KotlinTaskPlan(taskDir, tmpDir)

    val planPath = plan.template()
    assertTrue(Files.exists(planPath), "template() should create Plan.kt")
    assertTrue(planPath.toString().contains("src/main/kotlin"),
      "Plan.kt should be placed under src/main/kotlin")
  }

  @Test
  fun `template creates Plan kt with non-empty content`() {
    val taskDir = tmpDir.resolve("template-task2").also { Files.createDirectories(it) }
    val plan = KotlinTaskPlan(taskDir, tmpDir)

    val planPath = plan.template()
    assertTrue(planPath.toFile().length() > 0, "Plan.kt template should not be empty")
  }

  @Test
  fun `template Plan kt contains init function`() {
    val taskDir = tmpDir.resolve("template-task3").also { Files.createDirectories(it) }
    val plan = KotlinTaskPlan(taskDir, tmpDir)

    val planPath = plan.template()
    val content = planPath.toFile().readText()
    assertTrue(content.contains("fun init()"), "Template Plan.kt should contain init() function")
  }

  @Test
  fun `template Plan kt contains ServerState`() {
    val taskDir = tmpDir.resolve("template-task4").also { Files.createDirectories(it) }
    val plan = KotlinTaskPlan(taskDir, tmpDir)

    val planPath = plan.template()
    val content = planPath.toFile().readText()
    assertTrue(content.contains("ServerState"), "Template Plan.kt should contain ServerState")
  }

  // --- Engine type ---

  @Test
  fun `KotlinTaskPlan engine type is KOTLIN`() {
    val taskDir = tmpDir.resolve("engine-type-task").also { Files.createDirectories(it) }
    val plan = KotlinTaskPlan(taskDir, tmpDir)
    assertEquals(org.jetbrains.ifed.engine.api.common.ExecutionEngineType.KOTLIN, plan.engine)
  }

  @Test
  fun `KotlinTaskPlan filename is plan jar`() {
    val taskDir = tmpDir.resolve("filename-task").also { Files.createDirectories(it) }
    val plan = KotlinTaskPlan(taskDir, tmpDir)
    assertEquals("plan.jar", plan.filename)
  }

  private fun assertEquals(expected: Any, actual: Any) {
    kotlin.test.assertEquals(expected, actual)
  }
}
