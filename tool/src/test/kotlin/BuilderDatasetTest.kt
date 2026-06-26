package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCli::class)
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class BuilderDatasetTest {
  @TempDir
  lateinit var tmpDir: Path

  private val capture = OutputCapture()
  private val processes = mutableListOf<IFedProcess>()

  @AfterEach
  fun tearDown() {
    processes.reversed().forEach { it.close() }
    processes.clear()
    capture.close()
  }

  // --- Kotlin make()-based converter ---

  @Test
  fun `kotlin auto-discovery - make converter with no task yaml`() = runTest {
    val taskDir = tmpDir.resolve("kt-ctor-converter").also { Files.createDirectories(it) }
    val srcDir = taskDir.resolve("src/main/kotlin").also { Files.createDirectories(it) }

    srcDir.resolve("Plan.kt").toFile().writeText(
      """
      data class ServerState(val totalCount: Int)
      data class AgentState(val localCount: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class DataRecord(val count: Int)
      data class TransformedRecord(val feature: Double, val label: Int) {
        companion object {
          fun make(record: DataRecord): TransformedRecord? =
            TransformedRecord(feature = record.count * 2.0, label = record.count)
        }
      }

      fun init(): ServerState = ServerState(0)
      fun prepare(s: ServerState) = AgentState(0) to InterState(0)
      fun federate(state: AgentState, trans: Sequence<TransformedRecord>) =
        AgentState(state.localCount + trans.sumOf { it.label })
      fun aggregate(states: Sequence<AgentState>) = AggrState(states.sumOf { it.localCount })
      fun finalize(a: AggrState, i: InterState) = ServerState(a.aggCount + i.interCount)
      fun test() {}
    """.trimIndent()
    )

    taskDir.resolve("type").toFile().writeText("KOTLIN")

    val plan = KotlinTaskPlan(taskDir, tmpDir.resolve("out-ctor").also { Files.createDirectories(it) })

    val fields = plan.datasetFields()
    assertTrue(fields.containsKey("Data"), "should discover base 'Data' from DataRecord: $fields")
    assertFalse(fields.containsKey("Transformed"), "virtual 'Transformed' should not appear: $fields")
    assertEquals("kotlin.Int", fields["Data"]!!["count"], "base schema from DataRecord: $fields")

    val artifacts = plan.compile()
    val zip = ZipFile(artifacts.serverPlan.toFile())
    val entry = zip.getEntry("builders.json")
    assertNotNull(entry, "must have builders.json with auto-discovered converter")
    val content = zip.getInputStream(entry).bufferedReader().readText()
    assertTrue(content.contains("Data"), "builders.json base_dataset: $content")
    assertTrue(content.contains("Transformed"), "builders.json function_name: $content")
    zip.close()
  }

  // --- Kotlin make()-based converter with task.yaml base override ---

  @Test
  @Tag("pytorch")
  fun `kotlin make converter - serialize and test`() = runTest {
    val taskDir = tmpDir.resolve("kt-ctor-base").also { Files.createDirectories(it) }
    val srcDir = taskDir.resolve("src/main/kotlin").also { Files.createDirectories(it) }

    srcDir.resolve("Plan.kt").toFile().writeText(
      $$"""
      data class ServerState(val totalCount: Int)
      data class AgentState(val localCount: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class BaseRecord(val count: Int)
      data class TransformedRecord(val doubled: Int) {
        companion object {
          fun make(record: BaseRecord): TransformedRecord? =
            TransformedRecord(doubled = record.count * 2)
        }
      }

      fun init(): ServerState = ServerState(0)
      fun prepare(s: ServerState): Pair<AgentState, InterState> = AgentState(s.totalCount / 2) to InterState(s.totalCount)
      fun federate(s: AgentState, transformed: Sequence<TransformedRecord>): AgentState =
        AgentState(s.localCount + transformed.sumOf { it.doubled })
      fun aggregate(states: Sequence<AgentState>): AggrState = AggrState(states.sumOf { it.localCount })
      fun finalize(a: AggrState, i: InterState): ServerState = ServerState(a.aggCount + i.interCount)
      fun test() {
        val s = init()
        val (a, i) = prepare(s)
        val data = sequenceOf(TransformedRecord(doubled = 10))
        val r = federate(a, data)
        val agg = aggregate(sequenceOf(r))
        println("finalize() => ${finalize(agg, i)}")
      }
    """.trimIndent()
    )

    taskDir.resolve("type").toFile().writeText("KOTLIN")

    val plan = KotlinTaskPlan(taskDir, tmpDir.resolve("out").also { Files.createDirectories(it) })

    // Base dataset inferred from constructor: BaseRecord -> "Base"
    val fields = plan.datasetFields()
    assertTrue(fields.containsKey("Base"), "base dataset 'Base' from BaseRecord: $fields")
    assertFalse(fields.containsKey("Transformed"), "virtual 'Transformed' should not appear: $fields")
    assertTrue(fields["Base"]!!.containsKey("count"), "base schema inferred from BaseRecord: $fields")

    val artifacts = plan.compile()
    assertTrue(artifacts.serverPlan.toFile().exists())
    val zip = ZipFile(artifacts.serverPlan.toFile())
    val buildersEntry = zip.getEntry("builders.json")
    assertNotNull(buildersEntry, "JAR should contain builders.json")
    val buildersContent = zip.getInputStream(buildersEntry).bufferedReader().readText()
    assertTrue(buildersContent.contains("Transformed"), "builders.json should reference Transformed: $buildersContent")
    assertTrue(buildersContent.contains("Base"), "builders.json should reference base dataset: $buildersContent")
    zip.close()

    ifed("task play $taskDir").also {
      assertTrue(it.output().contains("finalize()"), "test must succeed: ${it.output()}")
    }
  }

  // --- Kotlin generator (make()-based) ---

  @Test
  @Tag("pytorch")
  fun `kotlin generator - serialize and datasetFields`() = runTest {
    val taskDir = tmpDir.resolve("kt-generator").also { Files.createDirectories(it) }
    val srcDir = taskDir.resolve("src/main/kotlin").also { Files.createDirectories(it) }

    srcDir.resolve("Plan.kt").toFile().writeText(
      $$"""
      data class ServerState(val totalCount: Int)
      data class AgentState(val localCount: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class SyntheticRecord(val value: Int) {
        companion object {
          fun make(): SyntheticRecord? = SyntheticRecord(value = kotlin.random.Random.nextInt())
        }
      }

      fun init(): ServerState = ServerState(0)
      fun prepare(s: ServerState): Pair<AgentState, InterState> = AgentState(s.totalCount / 2) to InterState(s.totalCount)
      fun federate(s: AgentState, synthetic: Sequence<SyntheticRecord>): AgentState =
        AgentState(s.localCount + synthetic.sumOf { it.value })
      fun aggregate(states: Sequence<AgentState>): AggrState = AggrState(states.sumOf { it.localCount })
      fun finalize(a: AggrState, i: InterState): ServerState = ServerState(a.aggCount + i.interCount)
      fun test() {
        val s = init()
        val (a, i) = prepare(s)
        val data = sequenceOf(SyntheticRecord.make()!!)
        val r = federate(a, data)
        val agg = aggregate(sequenceOf(r))
        println("finalize() => ${finalize(agg, i)}")
      }
    """.trimIndent()
    )

    taskDir.resolve("type").toFile().writeText("KOTLIN")

    val plan = KotlinTaskPlan(taskDir, tmpDir.resolve("out").also { Files.createDirectories(it) })

    val fields = plan.datasetFields()
    assertTrue(fields.isEmpty(), "generator should be omitted from datasetFields: $fields")

    val artifacts = plan.compile()
    assertTrue(artifacts.serverPlan.toFile().exists())
    val zip = ZipFile(artifacts.serverPlan.toFile())
    val buildersEntry = zip.getEntry("builders.json")
    assertNotNull(buildersEntry, "JAR should contain builders.json")
    zip.close()

    ifed("task play $taskDir").also {
      assertTrue(it.output().contains("finalize()"), "test must succeed: ${it.output()}")
    }
  }

  // --- Kotlin datasetFields() tests ---

  @Test
  fun `kotlin make converter - datasetFields returns base name with base schema`() {
    val taskDir = tmpDir.resolve("kt-fields").also { Files.createDirectories(it) }
    val srcDir = taskDir.resolve("src/main/kotlin").also { Files.createDirectories(it) }

    srcDir.resolve("Plan.kt").toFile().writeText(
      """
      data class ServerState(val totalCount: Int)
      data class AgentState(val localCount: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class BaseRecord(val count: Int)
      data class TransformedRecord(val doubled: Int) {
        companion object {
          fun make(record: BaseRecord): TransformedRecord? =
            TransformedRecord(doubled = record.count * 2)
        }
      }

      fun init(): ServerState = ServerState(0)
      fun prepare(s: ServerState) = AgentState(0) to InterState(0)
      fun federate(s: AgentState, transformed: Sequence<TransformedRecord>) = AgentState(0)
      fun aggregate(states: Sequence<AgentState>) = AggrState(0)
      fun finalize(a: AggrState, i: InterState) = ServerState(0)
      fun test() {}
    """.trimIndent()
    )

    taskDir.resolve("type").toFile().writeText("KOTLIN")

    val plan = KotlinTaskPlan(taskDir, tmpDir.resolve("out").also { Files.createDirectories(it) })
    val fields = plan.datasetFields()
    assertTrue(fields.containsKey("Base"), "fields should contain base 'Base' from BaseRecord: $fields")
    assertFalse(fields.containsKey("Transformed"), "virtual 'Transformed' should not appear: $fields")
    assertTrue(fields["Base"]!!.containsKey("count"), "base schema inferred from BaseRecord: $fields")
  }

  // --- Kotlin auto-discovery tests ---

  @Test
  fun `kotlin auto-discovery - converter discovered without task yaml datasets`() = runTest {
    val taskDir = tmpDir.resolve("kt-auto-converter").also { Files.createDirectories(it) }
    val srcDir = taskDir.resolve("src/main/kotlin").also { Files.createDirectories(it) }

    srcDir.resolve("Plan.kt").toFile().writeText(
      """
      data class ServerState(val totalCount: Int)
      data class AgentState(val localCount: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class RawRecord(val count: Int)
      data class TransformedRecord(val doubled: Int) {
        companion object {
          fun make(record: RawRecord): TransformedRecord? =
            TransformedRecord(doubled = record.count * 2)
        }
      }

      fun init(): ServerState = ServerState(0)
      fun prepare(s: ServerState) = AgentState(0) to InterState(0)
      fun federate(s: AgentState, transformed: Sequence<TransformedRecord>) = AgentState(0)
      fun aggregate(states: Sequence<AgentState>) = AggrState(0)
      fun finalize(a: AggrState, i: InterState) = ServerState(0)
      fun test() {}
    """.trimIndent()
    )

    taskDir.resolve("type").toFile().writeText("KOTLIN")

    val plan = KotlinTaskPlan(taskDir, tmpDir.resolve("out-auto").also { Files.createDirectories(it) })

    val fields = plan.datasetFields()
    assertTrue(fields.containsKey("Raw"), "should auto-discover base 'Raw' from RawRecord: $fields")
    assertFalse(fields.containsKey("Transformed"), "virtual 'Transformed' should not appear: $fields")
    assertTrue(fields["Raw"]!!.containsKey("count"), "base schema inferred from RawRecord: $fields")

    val artifacts = plan.compile()
    val zip = ZipFile(artifacts.serverPlan.toFile())
    val entry = zip.getEntry("builders.json")
    assertNotNull(entry, "auto-discovered builders should produce builders.json")
    val content = zip.getInputStream(entry).bufferedReader().readText()
    assertTrue(content.contains("Raw"), "builders.json should have inferred base_dataset: $content")
    zip.close()
  }

  @Test
  fun `kotlin auto-discovery - generator discovered without task yaml datasets`() = runTest {
    val taskDir = tmpDir.resolve("kt-auto-gen").also { Files.createDirectories(it) }
    val srcDir = taskDir.resolve("src/main/kotlin").also { Files.createDirectories(it) }

    srcDir.resolve("Plan.kt").toFile().writeText(
      """
      data class ServerState(val totalCount: Int)
      data class AgentState(val localCount: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class SyntheticRecord(val value: Int) {
        companion object {
          fun make(): SyntheticRecord? = SyntheticRecord(value = 42)
        }
      }

      fun init(): ServerState = ServerState(0)
      fun prepare(s: ServerState) = AgentState(0) to InterState(0)
      fun federate(s: AgentState, synthetic: Sequence<SyntheticRecord>) = AgentState(0)
      fun aggregate(states: Sequence<AgentState>) = AggrState(0)
      fun finalize(a: AggrState, i: InterState) = ServerState(0)
      fun test() {}
    """.trimIndent()
    )

    taskDir.resolve("type").toFile().writeText("KOTLIN")

    val plan = KotlinTaskPlan(taskDir, tmpDir.resolve("out-auto-gen").also { Files.createDirectories(it) })

    val fields = plan.datasetFields()
    assertTrue(fields.isEmpty(), "generator should be omitted from datasetFields: $fields")

    val artifacts = plan.compile()
    val zip = ZipFile(artifacts.serverPlan.toFile())
    val entry = zip.getEntry("builders.json")
    assertNotNull(entry, "auto-discovered generator should produce builders.json")
    zip.close()
  }

  @Test
  fun `kotlin auto-discovery - physical dataset when no secondary constructor`() = runTest {
    val taskDir = tmpDir.resolve("kt-auto-physical").also { Files.createDirectories(it) }
    val srcDir = taskDir.resolve("src/main/kotlin").also { Files.createDirectories(it) }

    srcDir.resolve("Plan.kt").toFile().writeText(
      """
      data class ServerState(val totalCount: Int)
      data class AgentState(val localCount: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class MyRecord(val x: Float, val y: Int)

      fun init(): ServerState = ServerState(0)
      fun prepare(s: ServerState) = AgentState(0) to InterState(0)
      fun federate(s: AgentState, data: Sequence<MyRecord>) = AgentState(0)
      fun aggregate(states: Sequence<AgentState>) = AggrState(0)
      fun finalize(a: AggrState, i: InterState) = ServerState(0)
      fun test() {}
    """.trimIndent()
    )

    taskDir.resolve("type").toFile().writeText("KOTLIN")

    val plan = KotlinTaskPlan(taskDir, tmpDir.resolve("out-auto-phys").also { Files.createDirectories(it) })

    val fields = plan.datasetFields()
    assertTrue(fields.containsKey("My"), "physical dataset 'My' from MyRecord: $fields")
    assertTrue(fields["My"]!!.containsKey("x"), "schema from MyRecord: $fields")
    assertTrue(fields["My"]!!.containsKey("y"), "schema from MyRecord: $fields")

    val artifacts = plan.compile()
    val zip = ZipFile(artifacts.serverPlan.toFile())
    val entry = zip.getEntry("builders.json")
    assertEquals(entry, null, "no builders.json for physical-only datasets")
    zip.close()
  }

}
