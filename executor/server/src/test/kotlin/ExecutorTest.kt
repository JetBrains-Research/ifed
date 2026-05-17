package org.jetbrains.ifed.executor.service

import io.temporal.activity.ActivityOptions
import io.temporal.client.WorkflowOptions
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import io.temporal.worker.Worker
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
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
import org.jetbrains.ifed.executor.api.*
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration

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

@WorkflowInterface
interface AggregationWorkflowThunk {
  @WorkflowMethod
  fun aggregate(args: AggregationArgs): AggregationResult
}

@WorkflowInterface
interface PreparationWorkflowThunk {
  @WorkflowMethod
  fun prepare(args: PreparationArgs): PreparationResult
}

@WorkflowInterface
interface FinalizationWorkflowThunk {
  @WorkflowMethod
  fun finalize(args: FinalizationArgs): FinalizationResult
}

class ExecutionWorkflowThunkImpl : AggregationWorkflowThunk, PreparationWorkflowThunk, FinalizationWorkflowThunk {
  private val activity = Workflow.newActivityStub(
    ExecutionActivity::class.java,
    ActivityOptions.newBuilder()
      .setTaskQueue(Constants.EXECUTION_TASK_QUEUE)
      .setStartToCloseTimeout(Duration.ofMinutes(1))
      .build()
  )

  override fun aggregate(args: AggregationArgs) = activity.aggregate(args)
  override fun prepare(args: PreparationArgs) = activity.prepare(args)
  override fun finalize(args: FinalizationArgs) = activity.finalize(args)
}

class ExecutorTest {
  @TempDir
  lateinit var tmpDir: Path

  @RegisterExtension
  val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
    .registerWorkflowImplementationTypes(ExecutionWorkflowThunkImpl::class.java)
    .setDoNotStart(true)
    .build()

  lateinit var storageSpec: ArtifactStorageSpec.Fs
  lateinit var storage: ArtifactStorage

  @BeforeEach
  fun setUp() {
    storageSpec = ArtifactStorageSpec.Fs(rootDir = tmpDir)
    storage = createArtifactStorage(storageSpec)
  }

  private fun registerActivity(testEnv: TestWorkflowEnvironment): ExecutionActivityImpl {
    val activityWorker = testEnv.newWorker(Constants.EXECUTION_TASK_QUEUE)
    val engines = InprocServerEngineFactory(InprocServerEngineConfig())
    val activity = ExecutionActivityImpl(engines, tmpDir)
    activityWorker.registerActivitiesImplementations(activity)
    return activity
  }

  @Test
  fun testAggregation(testEnv: TestWorkflowEnvironment, worker: Worker) = runTest {
    val activity = registerActivity(testEnv)
    testEnv.start()

    val workflow = testEnv.workflowClient.newWorkflowStub(
      AggregationWorkflowThunk::class.java,
      WorkflowOptions.newBuilder().setTaskQueue(worker.taskQueue).build()
    )

    val plan = """
      data class TestAgentState(val value: Int)
      data class TestAggregatedState(val sum: Int)

      fun aggregate(states: Sequence<TestAgentState>): TestAggregatedState {
        return TestAggregatedState(states.sumOf { it.value })
      }
    """

    val args = AggregationArgs(
      taskId = "",
      iterationNumber = 0,
      plan = storage.upload(compile(plan, tmpDir.toFile()), "plan.jar"),
      agentStates = ArtifactGroupReference(
        dir = "",
        refs = listOf(
          storage.write("agent1.bin", TestAgentState(1).toProto().toByteArray().inputStream()),
          storage.write("agent2.bin", TestAgentState(2).toProto().toByteArray().inputStream()),
          storage.write("agent3.bin", TestAgentState(3).toProto().toByteArray().inputStream()),
        )
      ),
      aggrState = "aggr.bin",
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      storage = storageSpec,
    )

    val result = workflow.aggregate(args)
    val aggregated = storage.read(result.aggrState).use { fromProto<TestAggregatedState>(ByteString(it.readBytes())) }
    assertEquals(6, aggregated.sum)
    activity.close()
  }

  @Test
  fun testPrepare(testEnv: TestWorkflowEnvironment, worker: Worker) = runTest {
    val activity = registerActivity(testEnv)
    testEnv.start()

    val workflow = testEnv.workflowClient.newWorkflowStub(
      PreparationWorkflowThunk::class.java,
      WorkflowOptions.newBuilder().setTaskQueue(worker.taskQueue).build()
    )

    val code = """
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
      plan = storage.upload(compile(code, tmpDir.toFile()), "plan.jar"),
      serverState = storage.write("server_state.bin", TestServerState(3).toProto().toByteArray().inputStream()),
      interState = "inter.bin",
      agentState = "agent.bin",
    )

    val result = workflow.prepare(args)
    val agentState = storage.read(result.agentState).use { fromProto<TestAgentState>(ByteString(it.readBytes())) }
    val interState =
      storage.read(result.interState).use { fromProto<TestIntermediateState>(ByteString(it.readBytes())) }
    assertEquals(9, agentState.value)
    assertEquals(9, interState.value)
    activity.close()
  }

  @Test
  fun testFinalize(testEnv: TestWorkflowEnvironment, worker: Worker) = runTest {
    val activity = registerActivity(testEnv)
    testEnv.start()

    val workflow = testEnv.workflowClient.newWorkflowStub(
      FinalizationWorkflowThunk::class.java,
      WorkflowOptions.newBuilder().setTaskQueue(worker.taskQueue).build()
    )

    val code = """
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
      plan = storage.upload(compile(code, tmpDir.toFile()), "plan.jar"),
      interState = storage.write("inter_state.bin", TestIntermediateState(9).toProto().toByteArray().inputStream()),
      aggrState = storage.write("aggr_state.bin", TestAggregatedState(7).toProto().toByteArray().inputStream()),
      serverState = "server.bin",
    )

    val result = workflow.finalize(args)
    val serverState = storage.read(result.serverState).use { fromProto<TestServerState>(ByteString(it.readBytes())) }
    assertEquals(16, serverState.value)
    activity.close()
  }
}
