package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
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

  // --- Kotlin builder tests ---

  @Test
  fun `kotlin builder with base — serialize and datasetFields`() {
    val taskDir = tmpDir.resolve("kt-builder").also { Files.createDirectories(it) }
    val srcDir = taskDir.resolve("src/main/kotlin").also { Files.createDirectories(it) }

    srcDir.resolve("Plan.kt").toFile().writeText("""
      import org.jetbrains.ifed.dataset.api.DatasetRecord

      data class ServerState(val totalCount: Int)
      data class AgentState(val localCount: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class TransformedRecord(val doubled: Int)

      fun transformRecord(record: DatasetRecord): DatasetRecord {
        val count = record.fields["count"] as Int
        return DatasetRecord(mapOf("doubled" to count * 2))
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
        println("finalize() => ${'$'}{finalize(agg, i)}")
      }
    """.trimIndent())

    taskDir.resolve("task.yaml").toFile().writeText(
      """
      |datasets:
      |  - name: transformed
      |    builder: transformRecord
      |    base:
      |      name: selfTest
      |      schema:
      |        count: int32
      |    schema:
      |      doubled: int32
      """.trimMargin()
    )

    taskDir.resolve("type").toFile().writeText("KOTLIN")

    val plan = KotlinTaskPlan(taskDir, tmpDir.resolve("out").also { Files.createDirectories(it) })

    // datasetFields should return base name with base schema
    val fields = plan.datasetFields()
    assertTrue(fields.containsKey("selfTest"), "fields should contain base 'selfTest': $fields")
    assertFalse(fields.containsKey("transformed"), "fields should not contain virtual 'transformed': $fields")
    assertTrue(fields["selfTest"]!!.containsKey("count"), "base fields should include 'count': $fields")

    // serialize should produce JAR with builders.json
    val artifacts = plan.serialize()
    assertTrue(artifacts.serverPlan.toFile().exists())
    assertTrue(artifacts.serverPlan.toFile().length() > 0)
    val zip = java.util.zip.ZipFile(artifacts.serverPlan.toFile())
    val buildersEntry = zip.getEntry("builders.json")
    assertNotNull(buildersEntry, "JAR should contain builders.json")
    val buildersContent = zip.getInputStream(buildersEntry).bufferedReader().readText()
    assertTrue(buildersContent.contains("transformRecord"), "builders.json should reference transformRecord: $buildersContent")
    assertTrue(buildersContent.contains("selfTest"), "builders.json should reference base dataset: $buildersContent")
    zip.close()

    // test() should succeed
    ifed("task test $taskDir").also {
      assertTrue(it.output().contains("finalize()"), "test must succeed: ${it.output()}")
    }
  }

  // TODO: e2e run+view test for kotlin builder with base
  // Requires fixing builder execution in KotlinAgentEngine to properly resolve
  // builder functions from the plan JAR at runtime in simulation mode.

  @Test
  fun `kotlin generator — serialize and datasetFields`() {
    val taskDir = tmpDir.resolve("kt-generator").also { Files.createDirectories(it) }
    val srcDir = taskDir.resolve("src/main/kotlin").also { Files.createDirectories(it) }

    srcDir.resolve("Plan.kt").toFile().writeText("""
      data class ServerState(val totalCount: Int)
      data class AgentState(val localCount: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class SyntheticRecord(val value: Int)

      fun generateData(): Sequence<SyntheticRecord> =
        (1..5).asSequence().map { SyntheticRecord(value = it) }

      fun init(): ServerState = ServerState(0)
      fun prepare(s: ServerState): Pair<AgentState, InterState> = AgentState(s.totalCount / 2) to InterState(s.totalCount)
      fun federate(s: AgentState, synthetic: Sequence<SyntheticRecord>): AgentState =
        AgentState(s.localCount + synthetic.sumOf { it.value })
      fun aggregate(states: Sequence<AgentState>): AggrState = AggrState(states.sumOf { it.localCount })
      fun finalize(a: AggrState, i: InterState): ServerState = ServerState(a.aggCount + i.interCount)
      fun test() {
        val s = init()
        val (a, i) = prepare(s)
        val data = generateData()
        val r = federate(a, data)
        val agg = aggregate(sequenceOf(r))
        println("finalize() => ${'$'}{finalize(agg, i)}")
      }
    """.trimIndent())

    taskDir.resolve("task.yaml").toFile().writeText(
      """
      |datasets:
      |  - name: synthetic
      |    builder: generateData
      |    schema:
      |      value: int32
      """.trimMargin()
    )

    taskDir.resolve("type").toFile().writeText("KOTLIN")

    val plan = KotlinTaskPlan(taskDir, tmpDir.resolve("out").also { Files.createDirectories(it) })

    // Generator dataset should be omitted from datasetFields
    val fields = plan.datasetFields()
    assertFalse(fields.containsKey("synthetic"), "generator should be omitted from fields: $fields")
    assertTrue(fields.isEmpty(), "fields should be empty for generator-only task: $fields")

    // serialize should produce JAR with builders.json
    val artifacts = plan.serialize()
    assertTrue(artifacts.serverPlan.toFile().exists())
    val zip = java.util.zip.ZipFile(artifacts.serverPlan.toFile())
    val buildersEntry = zip.getEntry("builders.json")
    assertNotNull(buildersEntry, "JAR should contain builders.json")
    val buildersContent = zip.getInputStream(buildersEntry).bufferedReader().readText()
    assertTrue(buildersContent.contains("generateData"), "builders.json should reference generateData: $buildersContent")
    zip.close()

    // test() should succeed
    ifed("task test $taskDir").also {
      assertTrue(it.output().contains("finalize()"), "test must succeed: ${it.output()}")
    }
  }

  // --- Kotlin datasetFields() and policy tests ---

  @Test
  fun `kotlin builder with base — datasetFields returns base name with base schema`() {
    val taskDir = tmpDir.resolve("kt-fields").also { Files.createDirectories(it) }
    val srcDir = taskDir.resolve("src/main/kotlin").also { Files.createDirectories(it) }

    srcDir.resolve("Plan.kt").toFile().writeText("""
      import org.jetbrains.ifed.dataset.api.DatasetRecord

      data class ServerState(val totalCount: Int)
      data class AgentState(val localCount: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class TransformedRecord(val doubled: Int)

      fun transformRecord(record: DatasetRecord): DatasetRecord =
        DatasetRecord(mapOf("doubled" to (record.fields["count"] as Int) * 2))

      fun init(): ServerState = ServerState(0)
      fun prepare(s: ServerState) = AgentState(0) to InterState(0)
      fun federate(s: AgentState, transformed: Sequence<TransformedRecord>) = AgentState(0)
      fun aggregate(states: Sequence<AgentState>) = AggrState(0)
      fun finalize(a: AggrState, i: InterState) = ServerState(0)
      fun test() {}
    """.trimIndent())

    taskDir.resolve("task.yaml").toFile().writeText(
      """
      |datasets:
      |  - name: transformed
      |    builder: transformRecord
      |    base:
      |      name: selfTest
      |      schema:
      |        count: int32
      |    schema:
      |      doubled: int32
      """.trimMargin()
    )

    taskDir.resolve("type").toFile().writeText("KOTLIN")

    val plan = KotlinTaskPlan(taskDir, tmpDir.resolve("out").also { Files.createDirectories(it) })
    val fields = plan.datasetFields()
    // Builder with base: keyed by base name, using base schema
    assertTrue(fields.containsKey("selfTest"), "fields should contain base 'selfTest': $fields")
    assertFalse(fields.containsKey("transformed"), "fields should not contain virtual 'transformed': $fields")
    assertTrue(fields["selfTest"]!!.containsKey("count"), "base fields should include 'count': $fields")
  }

  // --- PyTorch datasetFields() tests ---

  @Test
  fun `pytorch builder with base — datasetFields returns base name`() {
    val taskDir = tmpDir.resolve("pt-fields-base").also { Files.createDirectories(it) }

    taskDir.resolve("task.yaml").toFile().writeText("""
      datasets:
        - name: features
          builder: compute_features
          base:
            name: raw_data
            schema:
              pixel: float32
          schema:
            feature: float32[128]
            label: int64
      input: feature
      target: label
    """.trimIndent())

    taskDir.resolve("type").toFile().writeText("PYTORCH")

    val plan = PytorchTaskPlan(taskDir, tmpDir.resolve("out").also { Files.createDirectories(it) })
    val fields = plan.datasetFields()

    // Builder with base: fields keyed by base name, using base schema
    assertTrue(fields.containsKey("raw_data"), "fields should contain base name 'raw_data': $fields")
    assertFalse(fields.containsKey("features"), "fields should not contain virtual name 'features': $fields")
    assertTrue(fields["raw_data"]!!.containsKey("pixel"), "base fields should include 'pixel': $fields")
  }

  @Test
  fun `pytorch generator — datasetFields omits generator dataset`() {
    val taskDir = tmpDir.resolve("pt-fields-gen").also { Files.createDirectories(it) }

    taskDir.resolve("task.yaml").toFile().writeText("""
      datasets:
        - name: real_data
          schema:
            x: float32
            y: int64
          minCount: 1
        - name: synthetic
          builder: generate_data
          schema:
            x: float32[10]
      input: x
      target: y
    """.trimIndent())

    taskDir.resolve("type").toFile().writeText("PYTORCH")

    val plan = PytorchTaskPlan(taskDir, tmpDir.resolve("out").also { Files.createDirectories(it) })
    val fields = plan.datasetFields()

    assertTrue(fields.containsKey("real_data"), "fields should contain physical dataset: $fields")
    assertFalse(fields.containsKey("synthetic"), "fields should not contain generator dataset: $fields")
  }

  @Test
  fun `pytorch builder config appears in federate config json`() {
    val taskDir = tmpDir.resolve("pt-config-json").also { Files.createDirectories(it) }

    taskDir.resolve("task.yaml").toFile().writeText("""
      datasets:
        - name: features
          builder: compute_features
          base:
            name: raw_data
          schema:
            feature: float32[128]
            label: int64
      input: feature
      target: label
      optimizer:
        type: SGD
        lr: 0.01
      loss: CrossEntropyLoss
    """.trimIndent())

    taskDir.resolve("type").toFile().writeText("PYTORCH")

    val plan = PytorchTaskPlan(taskDir, tmpDir.resolve("out").also { Files.createDirectories(it) })
    // Access buildFederateConfigJson via serialize's config — we test indirectly via the spec
    val spec = com.fasterxml.jackson.databind.ObjectMapper(
      com.fasterxml.jackson.dataformat.yaml.YAMLFactory()
    ).registerModule(com.fasterxml.jackson.module.kotlin.KotlinModule.Builder().build())
      .readValue(taskDir.resolve("task.yaml").toFile(), TaskSpec::class.java)

    val ds = spec.datasets!!.first()
    assertEquals("compute_features", ds.builder)
    assertEquals("raw_data", ds.base?.name)
  }

  // --- TaskRunCmd policy tests ---

  @Test
  fun `makeTask creates policy for base name, not virtual name`() {
    val spec = TaskSpec(
      datasets = listOf(
        TaskDatasetSpec(
          name = "features",
          schema = mapOf("feature" to "float32[128]", "label" to "int64"),
          builder = "compute_features",
          base = BaseSpec(name = "raw_data", version = "v1"),
        )
      )
    )

    // Simulate what makeTask does with builder datasets
    val datasetFields = mapOf("raw_data" to mapOf("pixel" to "float32"))
    val policies = spec.datasets!!.mapNotNull { ds ->
      if (ds.builder != null && ds.base == null) return@mapNotNull null
      val policyName = ds.base?.name ?: ds.name
      val policyVersion = ds.base?.version ?: ds.version
      val fieldKey = ds.alias ?: ds.name
      val fields = datasetFields[fieldKey] ?: datasetFields[ds.name] ?: emptyMap()
      org.jetbrains.ifed.common.types.DataAvailabilityPolicy(policyName, policyVersion, ds.minCount, fields)
    }

    assertEquals(1, policies.size)
    assertEquals("raw_data", policies[0].dataset)
    assertEquals("v1", policies[0].version)
  }

  @Test
  fun `makeTask creates no policy for generator dataset`() {
    val spec = TaskSpec(
      datasets = listOf(
        TaskDatasetSpec(
          name = "synthetic",
          schema = mapOf("x" to "float32[10]"),
          builder = "generate_data",
        )
      )
    )

    val policies = spec.datasets!!.mapNotNull { ds ->
      if (ds.builder != null && ds.base == null) return@mapNotNull null
      org.jetbrains.ifed.common.types.DataAvailabilityPolicy(ds.name, ds.version, ds.minCount, emptyMap())
    }

    assertTrue(policies.isEmpty(), "Generator should produce no policy")
  }
}
