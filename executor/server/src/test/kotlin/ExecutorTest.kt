package org.jetbrains.ifed.executor.service

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.temporal.activity.ActivityOptions
import io.temporal.client.WorkflowOptions
import io.temporal.worker.WorkerFactory
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.decodeToString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.executor.api.*
import org.jetbrains.ifed.executor.core.ServerEngineContext
import org.jetbrains.ifed.temporal.server.TemporalServer
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration

@Serializable
data class TestServerState(val value: Int)

@Serializable
data class TestAgentState(val value: Int)

@Serializable
data class TestIntermediateState(val value: Int)

@Serializable
data class TestAggregatedState(val sum: Int)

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

@Testcontainers
class ExecutorTest {
  @TempDir
  lateinit var tmpDir: Path

  val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))

  @Container
  val temporal: TemporalServer = TemporalServer(rootDir)

  @Test
  fun testHealthCheck() = runTest {
    val ctx = ExecutorContext(temporal.endpoint, ServerEngineContext(tmpDir))
    ExecutorService(ctx).use { server ->
      server.start()
      val port = server.port()
      HttpClient(CIO).use { client ->
        val response = client.get("http://localhost:$port/")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("Ok", response.bodyAsText())
      }
    }
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun testAggregation() {
    val workers = WorkerFactory.newInstance(temporal.client)
    val worker = workers.newWorker("workflow-queue")
    worker.registerWorkflowImplementationTypes(ExecutionWorkflowThunkImpl::class.java)
    val workflow = temporal.client.newWorkflowStub(
      AggregationWorkflowThunk::class.java,
      WorkflowOptions.newBuilder().setTaskQueue("workflow-queue").build()
    )

    val code = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class TestAgentState(val value: Int)

      @Serializable
      data class TestAggregatedState(val sum: Int)

      fun aggregate(checkpoints: Sequence<TestAgentState>): TestAggregatedState {
        return TestAggregatedState(checkpoints.sumOf { it.value })
      }
    """

    // Write plan JAR file
    tmpDir.resolve("plan.jar").toFile().writeBytes(compile(code, tmpDir.toFile()).toByteArray())

    // Write agent states to files
    tmpDir.resolve("agent1.bin").toFile().writeBytes(ProtoBuf.encodeToByteArray(TestAgentState.serializer(), TestAgentState(1)))
    tmpDir.resolve("agent2.bin").toFile().writeBytes(ProtoBuf.encodeToByteArray(TestAgentState.serializer(), TestAgentState(2)))
    tmpDir.resolve("agent3.bin").toFile().writeBytes(ProtoBuf.encodeToByteArray(TestAgentState.serializer(), TestAgentState(3)))

    val args = AggregationArgs(
      taskId = "",
      iterationNumber = 0,
      plan = ArtifactReference("plan.jar", ""),
      agentStates = ArtifactGroupReference(
        dir = "",
        refs = listOf(
          ArtifactReference("agent1.bin", ""),
          ArtifactReference("agent2.bin", ""),
          ArtifactReference("agent3.bin", ""),
        )
      ),
      aggrState = "aggr.bin",
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      storage = ArtifactStorageSpec.Fs(rootDir = tmpDir)
    )

    workers.start()
    ExecutorService(ExecutorContext(temporal.endpoint, ServerEngineContext(tmpDir))).use { server ->
      server.start()
      val result = workflow.aggregate(args)
      val aggregated = ProtoBuf.decodeFromByteArray(TestAggregatedState.serializer(), tmpDir.resolve("aggr.bin").toFile().readBytes())
      assertEquals(6, aggregated.sum)
    }

    workers.shutdownNow()
    workers.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun testPrepare() {
    val workers = WorkerFactory.newInstance(temporal.client)
    val worker = workers.newWorker("workflow-queue")
    worker.registerWorkflowImplementationTypes(ExecutionWorkflowThunkImpl::class.java)
    val workflow = temporal.client.newWorkflowStub(
      PreparationWorkflowThunk::class.java,
      WorkflowOptions.newBuilder().setTaskQueue("workflow-queue").build()
    )

    val code = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class TestServerState(val value: Int)

      @Serializable
      data class TestAgentState(val value: Int)

      @Serializable
      data class TestIntermediateState(val value: Int)

      fun prepare(serverState: TestServerState): Pair<TestAgentState, TestIntermediateState> {
        val squared = serverState.value * serverState.value
        return TestAgentState(squared) to TestIntermediateState(squared)
      }
    """

    // Write plan JAR file
    tmpDir.resolve("plan.jar").toFile().writeBytes(compile(code, tmpDir.toFile()).toByteArray())

    // Write server state to file
    tmpDir.resolve("server_state.bin").toFile().writeBytes(ProtoBuf.encodeToByteArray(TestServerState.serializer(), TestServerState(3)))

    val args = PreparationArgs(
      taskId = "1",
      storage = ArtifactStorageSpec.Fs(rootDir = tmpDir),
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      plan = ArtifactReference("plan.jar", ""),
      serverState = ArtifactReference("server_state.bin", ""),
      interState = "inter.bin",
      agentState = "agent.bin",
    )

    workers.start()
    ExecutorService(ExecutorContext(temporal.endpoint, ServerEngineContext(tmpDir))).use { server ->
      server.start()
      val result = workflow.prepare(args)
      val agentState = ProtoBuf.decodeFromByteArray(TestAgentState.serializer(), tmpDir.resolve("agent.bin").toFile().readBytes())
      val interState = ProtoBuf.decodeFromByteArray(TestIntermediateState.serializer(), tmpDir.resolve("inter.bin").toFile().readBytes())
      assertEquals(9, agentState.value)
      assertEquals(9, interState.value)
    }

    workers.shutdownNow()
    workers.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun testFinalize() {
    val workers = WorkerFactory.newInstance(temporal.client)
    val worker = workers.newWorker("workflow-queue")
    worker.registerWorkflowImplementationTypes(ExecutionWorkflowThunkImpl::class.java)
    val workflow = temporal.client.newWorkflowStub(
      FinalizationWorkflowThunk::class.java,
      WorkflowOptions.newBuilder().setTaskQueue("workflow-queue").build()
    )

    val code = """
      import kotlinx.serialization.Serializable

      @Serializable
      data class TestServerState(val value: Int)

      @Serializable
      data class TestAggregatedState(val sum: Int)

      @Serializable
      data class TestIntermediateState(val value: Int)

      fun finalize(aggregatedState: TestAggregatedState, intermediateState: TestIntermediateState): TestServerState {
        return TestServerState(aggregatedState.sum + intermediateState.value)
      }
    """

    // Write plan JAR file
    tmpDir.resolve("plan.jar").toFile().writeBytes(compile(code, tmpDir.toFile()).toByteArray())

    // Write intermediate and aggregated states to files
    tmpDir.resolve("inter_state.bin").toFile().writeBytes(ProtoBuf.encodeToByteArray(TestIntermediateState.serializer(), TestIntermediateState(9)))
    tmpDir.resolve("aggr_state.bin").toFile().writeBytes(ProtoBuf.encodeToByteArray(TestAggregatedState.serializer(), TestAggregatedState(7)))

    val args = FinalizationArgs(
      taskId = "1",
      storage = ArtifactStorageSpec.Fs(rootDir = tmpDir),
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      plan = ArtifactReference("plan.jar", ""),
      interState = ArtifactReference("inter_state.bin", ""),
      aggrState = ArtifactReference("aggr_state.bin", ""),
      serverState = "server.bin",
    )

    workers.start()
    ExecutorService(ExecutorContext(temporal.endpoint, ServerEngineContext(tmpDir))).use { server ->
      server.start()
      val result = workflow.finalize(args)
      val serverState = ProtoBuf.decodeFromByteArray(TestServerState.serializer(), tmpDir.resolve("server.bin").toFile().readBytes())
      assertEquals(16, serverState.value)
    }

    workers.shutdownNow()
    workers.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)
  }
}
