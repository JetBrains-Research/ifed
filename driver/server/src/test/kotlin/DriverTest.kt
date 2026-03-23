import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.gcp.server.StorageEmulator
import org.jetbrains.ifed.assigner.core.AssignerCoreContext
import org.jetbrains.ifed.assigner.core.DependencyConfig
import org.jetbrains.ifed.assigner.service.AssignerContext
import org.jetbrains.ifed.assigner.service.AssignerService
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.common.std.Platform
import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.http.TaskProgress
import org.jetbrains.ifed.driver.api.http.isFinished
import org.jetbrains.ifed.driver.client.DriverClient
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertNotNull
import org.testcontainers.junit.jupiter.Testcontainers

@Serializable
data class ServerState(val totalCount: Int) {
  companion object {
    @OptIn(ExperimentalSerializationApi::class)
    fun load(bytes: ByteArray): ServerState = ProtoBuf.decodeFromByteArray(serializer(), bytes)
  }
}

@Testcontainers
class DriverTest : FederatedTestBase() {

  @Test
  fun testEndToEnd() = runTest {
    val code = """
      data class ServerState(val totalCount: Int)
      data class AgentState(val localCount: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class DataRecord(val count: Int)

      fun init(): ServerState = ServerState(0)
      fun prepare(serverState: ServerState) = (AgentState(0) to InterState(interCount = serverState.totalCount))
      fun federate(state: AgentState, data: Sequence<DataRecord>) = AgentState(state.localCount + data.sumOf { it.count })
      fun aggregate(agentStates: Sequence<AgentState>) = AggrState(agentStates.map { it.localCount }.sum())
      fun finalize(aggrState: AggrState, interState: InterState) = ServerState(aggrState.aggCount + interState.interCount)
    """

    val plan = compile(code, tempDir.toFile())
    val client = DriverClient("http://localhost:${driver.port()}")
    val task = readTaskSpec("input/task-kotlin.json").let {
      val response = client.getUploads(listOf("plan.pb"))
      val uploadStorage = createArtifactStorage(response.storage)
      val upload = response.uploads["plan.pb"]!!
      val ref = uploadStorage.upload(plan, upload.uploadUri).copy(path = upload.path)
      it.copy(
        computation = it.computation.copy(serverPlan = ref, agentPlan = ref)
      )
    }

    var status = client.createTask(task)
    while (!status.isFinished()) {
      delay(200)
      status = client.getTaskStatus(status.taskId)
    }

    assertEquals(null, status.error)
    assertNotNull(status.result)

    val resultStorage = createArtifactStorage(status.result!!.storage)
    val actual = ServerState.load(resultStorage.read(status.result!!.targetState).readBytes())
    assertEquals(2 * ((5 + 3 + 7) + (9 + 10 + 11)), actual.totalCount)
  }

  @Test
  fun `task status reports progress during execution`() = runTest {
    val code = """
      data class ServerState(val totalCount: Int)
      data class AgentState(val localCount: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class DataRecord(val count: Int)

      fun init(): ServerState = ServerState(0)
      fun prepare(serverState: ServerState) = (AgentState(0) to InterState(interCount = serverState.totalCount))
      fun federate(state: AgentState, data: Sequence<DataRecord>) = AgentState(state.localCount + data.sumOf { it.count })
      fun aggregate(agentStates: Sequence<AgentState>) = AggrState(agentStates.map { it.localCount }.sum())
      fun finalize(aggrState: AggrState, interState: InterState) = ServerState(aggrState.aggCount + interState.interCount)
    """

    val plan = compile(code, tempDir.toFile())
    val client = DriverClient("http://localhost:${driver.port()}")
    val task = readTaskSpec("input/task-kotlin.json").let {
      val response = client.getUploads(listOf("plan.pb"))
      val uploadStorage = createArtifactStorage(response.storage)
      val upload = response.uploads["plan.pb"]!!
      val ref = uploadStorage.upload(plan, upload.uploadUri).copy(path = upload.path)
      it.copy(
        computation = it.computation.copy(serverPlan = ref, agentPlan = ref)
      )
    }

    var status = client.createTask(task)
    val validPhases = IterationPhase.entries.toSet()
    val progressSnapshots = mutableListOf<TaskProgress>()

    while (!status.isFinished()) {
      delay(200)
      status = client.getTaskStatus(status.taskId)
      val progress = status.progress
      if (progress != null) {
        progressSnapshots.add(progress)
      }
    }

    assertEquals(null, status.error)
    assertNotNull(status.result)

    assertTrue(progressSnapshots.isNotEmpty(), "Expected at least one status poll to return non-null progress")

    progressSnapshots.forEach { p ->
      assertTrue(p.totalIterations >= 0, "totalIterations must be non-negative, got ${p.totalIterations}")
      assertTrue(p.currentIteration >= 0, "currentIteration must be non-negative, got ${p.currentIteration}")
      assertTrue(p.percentage in 0..100, "percentage must be between 0 and 100, got ${p.percentage}")
      assertTrue(p.submissionsExpected >= 0, "submissionsExpected must be non-negative, got ${p.submissionsExpected}")
      assertTrue(p.submissionsReceived >= 0, "submissionsReceived must be non-negative, got ${p.submissionsReceived}")
    }

    assertTrue(
      progressSnapshots.any { it.totalIterations > 0 },
      "At least one snapshot should have totalIterations > 0"
    )
  }

  private fun stubDependencyConfig(tmpDir: Path): DependencyConfig {
    val np = Platform.native ?: error("Unsupported platform")
    val depsRoot = tmpDir.resolve("dep-storage")
    val version = "stub"
    val name = "pytorch-agent-bridge"

    // Create a stub tarball in filesystem storage
    val tarDir = depsRoot.resolve("deps/$name/$version")
    Files.createDirectories(tarDir)
    val tarPath = tarDir.resolve("${np.id}-cpu.tar.gz")
    createStubTarGz(tarPath)

    val checksum = computeSha256(tarPath)
    tarDir.resolve("${np.id}-cpu.tar.gz.sha256").toFile().writeText(checksum)

    return DependencyConfig(
      ArtifactStorageSpec.Fs(rootDir = depsRoot),
    )
  }

  private fun createStubTarGz(dest: Path) {
    org.jetbrains.ifed.common.std.TarGz.create(dest, mapOf("stub.txt" to "stub".toByteArray()))
  }

  private fun computeSha256(path: Path): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    val dis = java.security.DigestInputStream(Files.newInputStream(path), digest)
    dis.use { it.readBytes() }
    return digest.digest().toHexString()
  }

  suspend fun runAgents(): AgentHiveControl {
    val populationDir = resource("input")
    val assignerPort = assigner.port()
    val assignerEndpoint = "http://localhost:$assignerPort"
    return AgentHiveControl().apply {
      val agents = prepareRuntimes(serverEndpoint = assignerEndpoint, agentsDir = populationDir, tmpDir = tempDir)
      runAll(agents)
    }
  }
}
