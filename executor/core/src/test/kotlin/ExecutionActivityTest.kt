import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.Serializable
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.common.serialize.fromProto
import org.jetbrains.ifed.common.serialize.toProto
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.factory.inproc.server.InprocServerEngineConfig
import org.jetbrains.ifed.engine.factory.inproc.server.InprocServerEngineFactory
import org.jetbrains.ifed.executor.api.AggregationArgs
import org.jetbrains.ifed.executor.api.FinalizationArgs
import org.jetbrains.ifed.executor.api.PreparationArgs
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

@Serializable
data class TestServerState(val value: Int) {
  companion object
}

@Serializable
data class TestAgentState(val value: Int) {
  companion object
}

@Serializable
data class TestIntermediateState(val value: Int) {
  companion object
}

@Serializable
data class TestAggregatedState(val sum: Int) {
  companion object
}

class ExecutionActivityTest {
  @TempDir
  lateinit var tmpDir: Path

  lateinit var storageSpec: ArtifactStorageSpec.Fs
  lateinit var storage: ArtifactStorage
  fun activity() = ExecutionActivityImpl(InprocServerEngineFactory(InprocServerEngineConfig()), tmpDir)

  @BeforeEach
  fun setUp() {
    storageSpec = ArtifactStorageSpec.Fs(rootDir = tmpDir)
    storage = createArtifactStorage(storageSpec)
  }

  @Test
  fun testAggregate() = runTest {
    val activity = activity()
    val plan = """
      data class AgentState(val value: Int)
      data class AggregatedState(val sum: Int)
      fun aggregate(states: Sequence<AgentState>) = AggregatedState(states.sumOf { it.value })
    """

    val args = AggregationArgs(
      taskId = "",
      iterationNumber = 0,
      plan = storage.write("plan.jar", compile(plan, tmpDir.toFile()).toFile().inputStream()),
      agentStates = ArtifactGroupReference(
        dir = "",
        refs = listOf(
          storage.write("agent1.bin", TestAgentState(1).toProto().toByteArray().inputStream()),
          storage.write("agent2.bin", TestAgentState(3).toProto().toByteArray().inputStream()),
          storage.write("agent3.bin", TestAgentState(5).toProto().toByteArray().inputStream()),
        )
      ),
      aggrState = "aggr.bin",
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      storage = storageSpec,
    )

    val result = activity.aggregate(args)
    val aggregated = storage.read(result.aggrState).use { fromProto<TestAggregatedState>(ByteString(it.readBytes())) }
    assertEquals(9, aggregated.sum)
  }

  @Test
  fun testPrepare() = runTest {
    val activity = activity()
    val plan = """
      data class TestServerState(val value: Int)
      data class TestAgentState(val value: Int)
      data class TestIntermediateState(val value: Int)

      fun prepare(serverState: TestServerState): Pair<TestAgentState, TestIntermediateState> {
        val squared = serverState.value * serverState.value
        return TestAgentState(squared) to TestIntermediateState(squared)
      }
    """

    val args = PreparationArgs(
      taskId = "1",
      storage = storageSpec,
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      plan = storage.write("plan.jar", compile(plan, tmpDir.toFile()).toFile().inputStream()),
      serverState = storage.write("server_state.bin", TestServerState(3).toProto().toByteArray().inputStream()),
      interState = "inter.bin",
      agentState = "agent.bin",
    )

    val result = activity.prepare(args)
    val agentState = storage.read(result.agentState).use { fromProto<TestAgentState>(ByteString(it.readBytes())) }
    val interState =
      storage.read(result.interState).use { fromProto<TestIntermediateState>(ByteString(it.readBytes())) }
    assertEquals(9, agentState.value)
    assertEquals(9, interState.value)
  }

  @Test
  fun testFinalize() = runTest {
    val activity = activity()
    val plan = """
      data class TestServerState(val value: Int)
      data class TestAggregatedState(val sum: Int)
      data class TestIntermediateState(val value: Int)

      fun finalize(aggregatedState: TestAggregatedState, intermediateState: TestIntermediateState): TestServerState {
        return TestServerState(aggregatedState.sum + intermediateState.value)
      }
    """

    val args = FinalizationArgs(
      taskId = "1",
      storage = storageSpec,
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      plan = storage.write("plan.jar", compile(plan, tmpDir.toFile()).toFile().inputStream()),
      interState = storage.write("inter_state.bin", TestIntermediateState(9).toProto().toByteArray().inputStream()),
      aggrState = storage.write("aggr_state.bin", TestAggregatedState(7).toProto().toByteArray().inputStream()),
      serverState = "server.bin",
    )

    val result = activity.finalize(args)
    val serverState = storage.read(result.serverState).use { fromProto<TestServerState>(ByteString(it.readBytes())) }
    assertEquals(16, serverState.value)
  }
}
