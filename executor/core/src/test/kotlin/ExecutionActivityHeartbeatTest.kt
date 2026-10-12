package org.jetbrains.ifed.executor.core

import io.temporal.activity.ActivityOptions
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.client.WorkflowStub
import io.temporal.common.RetryOptions
import io.temporal.testing.TestEnvironmentOptions
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.*
import org.jetbrains.ifed.executor.api.AggregationArgs
import org.jetbrains.ifed.executor.api.ExecutionActivity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicInteger

@WorkflowInterface
interface HeartbeatAggregationWorkflow {
  @WorkflowMethod
  fun execute(args: AggregationArgs): ArtifactReference
}

class HeartbeatAggregationWorkflowImpl : HeartbeatAggregationWorkflow {
  override fun execute(args: AggregationArgs): ArtifactReference = Workflow.newActivityStub(
    ExecutionActivity::class.java,
    ActivityOptions.newBuilder()
      .setTaskQueue("heartbeat-activity")
      .setHeartbeatTimeout(Duration.ofSeconds(1))
      .setStartToCloseTimeout(Duration.ofSeconds(10))
      .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(2).build())
      .build(),
  ).aggregate(args).aggrState
}

class ExecutionActivityHeartbeatTest {
  @TempDir
  lateinit var tmp: Path

  @Test
  fun `healthy aggregation outlives heartbeat timeout without duplicate execution`() = runAggregation(cancel = false)

  @Test
  fun `cancelled aggregation stops its engine promptly and cleans scratch files`() = runAggregation(cancel = true)

  private fun runAggregation(cancel: Boolean) = runBlocking {
    val spec = ArtifactStorageSpec.Fs(tmp.resolve("storage"))
    createArtifactStorage(spec).use { storage ->
      val plan = storage.write("plan", byteArrayOf(1).inputStream())
      val attempts = AtomicInteger()
      val started = CountDownLatch(1)
      val finished = CountDownLatch(1)
      val engine = object : ServerEngine {
        override suspend fun init(ctx: InitEngineContext) = error("unexpected init")
        override suspend fun prepare(ctx: PrepareEngineContext) = error("unexpected prepare")
        override suspend fun finalize(ctx: FinalizeEngineContext) = error("unexpected finalize")
        override suspend fun aggregate(ctx: AggregateEngineContext) {
          attempts.incrementAndGet()
          started.countDown()
          try {
            delay(if (cancel) 60_000 else 2500)
            Files.write(Path.of(ctx.aggrStatePath), byteArrayOf(42))
          } finally {
            finished.countDown()
          }
        }
      }
      val factory = object : ServerEngineFactory {
        override suspend fun start() = Unit
        override fun create(type: ExecutionEngineType) = engine
        override fun close() = Unit
      }
      ExecutionActivityImpl(factory, tmp.resolve("work")).use { activity ->
        TestWorkflowEnvironment.newInstance(
          TestEnvironmentOptions.newBuilder().setUseTimeskipping(false).build(),
        ).use { env ->
          env.newWorker("heartbeat-workflow").registerWorkflowImplementationTypes(HeartbeatAggregationWorkflowImpl::class.java)
          env.newWorker("heartbeat-activity").registerActivitiesImplementations(activity)
          env.start()
          val workflow = env.workflowClient.newWorkflowStub(
            HeartbeatAggregationWorkflow::class.java,
            WorkflowOptions.newBuilder().setTaskQueue("heartbeat-workflow").build(),
          )
          val args = AggregationArgs(
            taskId = "heartbeat", iterationNumber = 0, plan = plan,
            agentStates = ArtifactGroupReference("", emptyList()), aggrState = "result",
            engine = ComputationEngine(type = ExecutionEngineType.PYTORCH), storage = spec,
          )
          val result = WorkflowClient.execute<ArtifactReference> { workflow.execute(args) }
          if (cancel) {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            WorkflowStub.fromTyped(workflow).cancel()
            assertThrows<ExecutionException> { result.get(3, TimeUnit.SECONDS) }
            assertTrue(finished.await(3, TimeUnit.SECONDS))
          } else {
            val reference = result.get(10, TimeUnit.SECONDS)
            assertEquals("result", reference.path)
            assertEquals(listOf<Byte>(42), storage.read(reference).use { it.readBytes().toList() })
          }
          assertEquals(1, attempts.get())
          Files.walk(tmp.resolve("work/heartbeat/aggregate")).use { paths ->
            assertTrue(paths.noneMatch(Files::isRegularFile))
          }
        }
      }
    }
  }
}
