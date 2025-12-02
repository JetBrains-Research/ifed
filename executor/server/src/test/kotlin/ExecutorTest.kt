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
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.executor.api.*
import org.jetbrains.ifed.executor.core.ServerEngineContext
import org.jetbrains.ifed.temporal.server.TemporalServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path
import java.time.Duration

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

  @Test
  fun testAggregation() {
    val workers = WorkerFactory.newInstance(temporal.client)
    val worker = workers.newWorker("workflow-queue")
    worker.registerWorkflowImplementationTypes(ExecutionWorkflowThunkImpl::class.java)
    val workflow = temporal.client.newWorkflowStub(
      AggregationWorkflowThunk::class.java,
      WorkflowOptions.newBuilder().setTaskQueue("workflow-queue").build()
    )

    val args = AggregationArgs(
      taskId = "",
      iterationNumber = 0,
      plan = ArtifactReference.inplaceText("""{"agg": "sum"}"""),
      sourceCheckpoints = ArtifactGroupReference(
        dir = "/sources",
        refs = listOf(
          ArtifactReference.inplaceText("1"),
          ArtifactReference.inplaceText("2"),
          ArtifactReference.inplaceText("3"),
        )
      ),
      targetCheckpoint = "/target",
      engine = ComputationEngine(type = ExecutionEngineType.JSON),
      storage = ArtifactStorageSpec.InPath
    )

    workers.start()
    ExecutorService(ExecutorContext(temporal.endpoint, ServerEngineContext(tmpDir))).use { server ->
      server.start()
      val result = workflow.aggregate(args)
      assertEquals("6", result.checkpoint.path)
    }

    workers.shutdownNow()
    workers.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)
  }

  @Test
  fun testPrepare() {
    val workers = WorkerFactory.newInstance(temporal.client)
    val worker = workers.newWorker("workflow-queue")
    worker.registerWorkflowImplementationTypes(ExecutionWorkflowThunkImpl::class.java)
    val workflow = temporal.client.newWorkflowStub(
      PreparationWorkflowThunk::class.java,
      WorkflowOptions.newBuilder().setTaskQueue("workflow-queue").build()
    )

    val args = PreparationArgs(
      taskId = "1",
      storage = ArtifactStorageSpec.InPath,
      engine = ComputationEngine(type = ExecutionEngineType.JSON),
      plan = ArtifactReference.inplaceText("""{"prepare": "square"}"""),
      serverCheckpoint = ArtifactReference.inplaceText("3"),
      interCheckpoint = "",
      agentCheckpoint = "",
    )

    workers.start()
    ExecutorService(ExecutorContext(temporal.endpoint, ServerEngineContext(tmpDir))).use { server ->
      server.start()
      val result = workflow.prepare(args)
      assertEquals(result.agentCheckpoint.path, "9")
      assertEquals(result.interCheckpoint.path, "9")
    }

    workers.shutdownNow()
    workers.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)
  }

  @Test
  fun testFinalize() {
    val workers = WorkerFactory.newInstance(temporal.client)
    val worker = workers.newWorker("workflow-queue")
    worker.registerWorkflowImplementationTypes(ExecutionWorkflowThunkImpl::class.java)
    val workflow = temporal.client.newWorkflowStub(
      FinalizationWorkflowThunk::class.java,
      WorkflowOptions.newBuilder().setTaskQueue("workflow-queue").build()
    )

    val args = FinalizationArgs(
      taskId = "1",
      storage = ArtifactStorageSpec.InPath,
      engine = ComputationEngine(type = ExecutionEngineType.JSON),
      plan = ArtifactReference.inplaceText("""{"finalize": "sum"}"""),
      interCheckpoint = ArtifactReference.inplaceText("9"),
      aggregatedCheckpoint = ArtifactReference.inplaceText("7"),
      serverCheckpoint = "",
    )

    workers.start()
    ExecutorService(ExecutorContext(temporal.endpoint, ServerEngineContext(tmpDir))).use { server ->
      server.start()
      val result = workflow.finalize(args)
      assertEquals(result.checkpoint.path, "16")
    }

    workers.shutdownNow()
    workers.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)
  }
}
