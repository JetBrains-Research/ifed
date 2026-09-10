import io.temporal.failure.ApplicationFailure
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.ChecksumMismatchException
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.common.serialize.toProto
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.factory.inproc.server.InprocServerEngineConfig
import org.jetbrains.ifed.engine.factory.inproc.server.InprocServerEngineFactory
import org.jetbrains.ifed.executor.api.AggregationArgs
import org.jetbrains.ifed.executor.api.FinalizationArgs
import org.jetbrains.ifed.executor.api.InitArgs
import org.jetbrains.ifed.executor.api.PreparationArgs
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

private const val PLAN_ERROR = "Worker execution failed: ValueError: nan encountered at strategies.py:884"
private const val WORKER_TIMEOUT = "Worker execution timed out after PT10M"

class ExecutionActivityNonRetryableTest {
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

  private suspend fun planRef(source: String): ArtifactReference =
    storage.write("plan-${System.nanoTime()}.jar", compile(source, tmpDir.toFile()).toFile().inputStream())

  private fun assertPermanent(block: () -> Unit) {
    val failure = assertThrows<ApplicationFailure>(block)
    assertTrue(failure.isNonRetryable)
    assertEquals(RuntimeException::class.java.name, failure.type)
    assertTrue(failure.originalMessage.contains("ValueError"))
    assertTrue(failure.originalMessage.contains("strategies.py:884"))
    assertTrue(failure.stackTrace.isNotEmpty())
  }

  private fun assertTransient(expectedMessage: String, block: () -> Unit) {
    val ex = assertThrows<RuntimeException>(block)
    assertFalse(ex is ApplicationFailure)
    assertEquals(expectedMessage, ex.message)
  }

  @Test
  fun initPermanentFailureIsNonRetryable() = runTest {
    val activity = activity()
    val ref = planRef(
      """
      data class TestServerState(val value: Int)
      fun init(): TestServerState = throw RuntimeException("$PLAN_ERROR")
      """
    )
    val args = InitArgs(
      taskId = "1",
      plan = ref,
      agentPlan = ref,
      serverState = "server.bin",
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      storage = storageSpec,
    )
    assertPermanent { activity.init(args) }
  }

  @Test
  fun initTransientFailureIsRethrownUnwrapped() = runTest {
    val activity = activity()
    val ref = planRef(
      """
      data class TestServerState(val value: Int)
      fun init(): TestServerState = throw RuntimeException("$WORKER_TIMEOUT")
      """
    )
    val args = InitArgs(
      taskId = "1",
      plan = ref,
      agentPlan = ref,
      serverState = "server.bin",
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      storage = storageSpec,
    )
    assertTransient(WORKER_TIMEOUT) { activity.init(args) }
  }

  @Test
  fun preparePermanentFailureIsNonRetryable() = runTest {
    val activity = activity()
    val ref = planRef(
      """
      data class TestServerState(val value: Int)
      data class TestAgentState(val value: Int)
      data class TestIntermediateState(val value: Int)
      fun prepare(serverState: TestServerState): Pair<TestAgentState, TestIntermediateState> =
        throw RuntimeException("$PLAN_ERROR")
      """
    )
    val args = PreparationArgs(
      taskId = "1",
      storage = storageSpec,
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      plan = ref,
      serverState = storage.write("server_state.bin", TestServerState(3).toProto().toByteArray().inputStream()),
      interState = "inter.bin",
      agentState = "agent.bin",
    )
    assertPermanent { activity.prepare(args) }
  }

  @Test
  fun prepareTransientFailureIsRethrownUnwrapped() = runTest {
    val activity = activity()
    val ref = planRef(
      """
      data class TestServerState(val value: Int)
      data class TestAgentState(val value: Int)
      data class TestIntermediateState(val value: Int)
      fun prepare(serverState: TestServerState): Pair<TestAgentState, TestIntermediateState> =
        throw RuntimeException("$WORKER_TIMEOUT")
      """
    )
    val args = PreparationArgs(
      taskId = "1",
      storage = storageSpec,
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      plan = ref,
      serverState = storage.write("server_state.bin", TestServerState(3).toProto().toByteArray().inputStream()),
      interState = "inter.bin",
      agentState = "agent.bin",
    )
    assertTransient(WORKER_TIMEOUT) { activity.prepare(args) }
  }

  @Test
  fun aggregatePermanentFailureIsNonRetryable() = runTest {
    val activity = activity()
    val ref = planRef(
      """
      data class TestAgentState(val value: Int)
      data class TestAggregatedState(val sum: Int)
      fun aggregate(states: Sequence<TestAgentState>): TestAggregatedState = throw RuntimeException("$PLAN_ERROR")
      """
    )
    val args = AggregationArgs(
      taskId = "",
      iterationNumber = 0,
      plan = ref,
      agentStates = ArtifactGroupReference(
        dir = "",
        refs = listOf(storage.write("agent1.bin", TestAgentState(1).toProto().toByteArray().inputStream())),
      ),
      aggrState = "aggr.bin",
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      storage = storageSpec,
    )
    assertPermanent { activity.aggregate(args) }
  }

  @Test
  fun aggregateTransientFailureIsRethrownUnwrapped() = runTest {
    val activity = activity()
    val ref = planRef(
      """
      data class TestAgentState(val value: Int)
      data class TestAggregatedState(val sum: Int)
      fun aggregate(states: Sequence<TestAgentState>): TestAggregatedState = throw RuntimeException("$WORKER_TIMEOUT")
      """
    )
    val args = AggregationArgs(
      taskId = "",
      iterationNumber = 0,
      plan = ref,
      agentStates = ArtifactGroupReference(
        dir = "",
        refs = listOf(storage.write("agent1.bin", TestAgentState(1).toProto().toByteArray().inputStream())),
      ),
      aggrState = "aggr.bin",
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      storage = storageSpec,
    )
    assertTransient(WORKER_TIMEOUT) { activity.aggregate(args) }
  }

  // POST /assigner/v1/task:submit copies AgentSubmission.checksum into AggregationArgs verbatim.
  @Test
  fun aggregateForgedSubmissionChecksumIsNonRetryable() = runTest {
    val activity = activity()
    val ref = planRef(
      """
      data class TestAgentState(val value: Int)
      data class TestAggregatedState(val sum: Int)
      fun aggregate(states: Sequence<TestAgentState>): TestAggregatedState =
        TestAggregatedState(states.sumOf { it.value })
      """
    )
    val real = storage.write("agent1.bin", TestAgentState(1).toProto().toByteArray().inputStream())
    val forged = real.copy(checksum = "0".repeat(64))
    val args = AggregationArgs(
      taskId = "",
      iterationNumber = 0,
      plan = ref,
      agentStates = ArtifactGroupReference(dir = "", refs = listOf(forged)),
      aggrState = "aggr.bin",
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      storage = storageSpec,
    )

    val failure = assertThrows<ApplicationFailure> { activity.aggregate(args) }
    assertTrue(failure.isNonRetryable)
    assertEquals(ChecksumMismatchException::class.java.name, failure.type)
  }

  @Test
  fun finalizePermanentFailureIsNonRetryable() = runTest {
    val activity = activity()
    val ref = planRef(
      """
      data class TestServerState(val value: Int)
      data class TestAggregatedState(val sum: Int)
      data class TestIntermediateState(val value: Int)
      fun finalize(aggregatedState: TestAggregatedState, intermediateState: TestIntermediateState): TestServerState =
        throw RuntimeException("$PLAN_ERROR")
      """
    )
    val args = FinalizationArgs(
      taskId = "1",
      storage = storageSpec,
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      plan = ref,
      interState = storage.write("inter_state.bin", TestIntermediateState(9).toProto().toByteArray().inputStream()),
      aggrState = storage.write("aggr_state.bin", TestAggregatedState(7).toProto().toByteArray().inputStream()),
      serverState = "server.bin",
    )
    assertPermanent { activity.finalize(args) }
  }

  @Test
  fun finalizeTransientFailureIsRethrownUnwrapped() = runTest {
    val activity = activity()
    val ref = planRef(
      """
      data class TestServerState(val value: Int)
      data class TestAggregatedState(val sum: Int)
      data class TestIntermediateState(val value: Int)
      fun finalize(aggregatedState: TestAggregatedState, intermediateState: TestIntermediateState): TestServerState =
        throw RuntimeException("$WORKER_TIMEOUT")
      """
    )
    val args = FinalizationArgs(
      taskId = "1",
      storage = storageSpec,
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      plan = ref,
      interState = storage.write("inter_state.bin", TestIntermediateState(9).toProto().toByteArray().inputStream()),
      aggrState = storage.write("aggr_state.bin", TestAggregatedState(7).toProto().toByteArray().inputStream()),
      serverState = "server.bin",
    )
    assertTransient(WORKER_TIMEOUT) { activity.finalize(args) }
  }
}
