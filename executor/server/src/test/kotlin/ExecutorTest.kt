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
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.Serializable
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.common.serialize.fromProto
import org.jetbrains.ifed.common.serialize.toProto
import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.executor.api.*
import org.jetbrains.ifed.temporal.server.TemporalServer
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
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

@Testcontainers
class ExecutorTest {
  @TempDir
  lateinit var tmpDir: Path

  val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))

  @Container
  val temporal: TemporalServer = TemporalServer(rootDir)

  lateinit var storageSpec: ArtifactStorageSpec.Fs
  lateinit var storage: ArtifactStorage

  val tlsContext by lazy {
    TlsContext(
      certPath = rootDir.resolve("temporal/certs/client.pem").toString(),
      keyPath = rootDir.resolve("temporal/certs/client.key").toString(),
      caPath = rootDir.resolve("temporal/certs/ca.cert").toString(),
      required = true
    )
  }

  @BeforeEach
  fun setUp() {
    storageSpec = ArtifactStorageSpec.Fs(rootDir = tmpDir)
    storage = createArtifactStorage(storageSpec)
  }

  @Test
  fun testHealthCheck() = runTest {
    val ctx = ExecutorContext(
      temporal.endpoint,
      sandbox = SandboxServerEngineConfig(
        tffBatchSize = 1,
        pool = WorkerPoolConfig(workerCount = 1, idleTimeout = java.time.Duration.ofMinutes(10)),
        isolation = IsolationConfig(memoryLimitMb = 512, cpuLimit = 1),
      ),
      tmpDir,
      tls = tlsContext
    )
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

  @Test
  fun testAggregation() = runTest {
    val workers = WorkerFactory.newInstance(temporal.client)
    val worker = workers.newWorker("workflow-queue")
    worker.registerWorkflowImplementationTypes(ExecutionWorkflowThunkImpl::class.java)
    val workflow = temporal.client.newWorkflowStub(
      AggregationWorkflowThunk::class.java,
      WorkflowOptions.newBuilder().setTaskQueue("workflow-queue").build()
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
      storage = storageSpec
    )

    workers.start()
    ExecutorService(
      ExecutorContext(
        temporal.endpoint,
        sandbox = SandboxServerEngineConfig(
          tffBatchSize = 1,
          pool = WorkerPoolConfig(workerCount = 1, idleTimeout = java.time.Duration.ofMinutes(10)),
          isolation = IsolationConfig(memoryLimitMb = 512, cpuLimit = 1),
        ),
        tmpDir,
        tls = tlsContext
      )
    ).use { server ->
      server.start()
      val result = workflow.aggregate(args)
      val aggregated = storage.read(result.aggrState).use { fromProto<TestAggregatedState>(ByteString(it.readBytes())) }
      assertEquals(6, aggregated.sum)
    }

    workers.shutdownNow()
    workers.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)
  }

  @Test
  fun testPrepare() = runTest {
    val workers = WorkerFactory.newInstance(temporal.client)
    val worker = workers.newWorker("workflow-queue")
    worker.registerWorkflowImplementationTypes(ExecutionWorkflowThunkImpl::class.java)
    val workflow = temporal.client.newWorkflowStub(
      PreparationWorkflowThunk::class.java,
      WorkflowOptions.newBuilder().setTaskQueue("workflow-queue").build()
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

    workers.start()
    ExecutorService(
      ExecutorContext(
        temporal.endpoint,
        sandbox = SandboxServerEngineConfig(
          tffBatchSize = 1,
          pool = WorkerPoolConfig(workerCount = 1, idleTimeout = java.time.Duration.ofMinutes(10)),
          isolation = IsolationConfig(memoryLimitMb = 512, cpuLimit = 1),
        ),
        tmpDir,
        tls = tlsContext
      )
    ).use { server ->
      server.start()
      val result = workflow.prepare(args)
      val agentState = storage.read(result.agentState).use { fromProto<TestAgentState>(ByteString(it.readBytes())) }
      val interState =
        storage.read(result.interState).use { fromProto<TestIntermediateState>(ByteString(it.readBytes())) }
      assertEquals(9, agentState.value)
      assertEquals(9, interState.value)
    }

    workers.shutdownNow()
    workers.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)
  }

  @Test
  fun testFinalize() = runTest {
    val workers = WorkerFactory.newInstance(temporal.client)
    val worker = workers.newWorker("workflow-queue")
    worker.registerWorkflowImplementationTypes(ExecutionWorkflowThunkImpl::class.java)
    val workflow = temporal.client.newWorkflowStub(
      FinalizationWorkflowThunk::class.java,
      WorkflowOptions.newBuilder().setTaskQueue("workflow-queue").build()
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

    workers.start()
    ExecutorService(
      ExecutorContext(
        temporal.endpoint,
        sandbox = SandboxServerEngineConfig(
          tffBatchSize = 1,
          pool = WorkerPoolConfig(workerCount = 1, idleTimeout = java.time.Duration.ofMinutes(10)),
          isolation = IsolationConfig(memoryLimitMb = 512, cpuLimit = 1),
        ),
        tmpDir,
        tls = tlsContext
      )
    ).use { server ->
      server.start()
      val result = workflow.finalize(args)
      val serverState = storage.read(result.serverState).use { fromProto<TestServerState>(ByteString(it.readBytes())) }
      assertEquals(16, serverState.value)
    }

    workers.shutdownNow()
    workers.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)
  }
}
