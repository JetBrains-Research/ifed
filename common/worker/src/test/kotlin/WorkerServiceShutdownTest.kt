package org.jetbrains.ifed.common.worker

import io.ktor.server.application.Application
import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityOptions
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowClientOptions
import io.temporal.client.WorkflowOptions
import io.temporal.testing.TestEnvironmentOptions
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testserver.TestServer
import io.temporal.worker.Worker
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.jetbrains.ifed.common.temporal.withActivityHeartbeat
import org.slf4j.LoggerFactory
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@ActivityInterface
interface ShutdownAggregation {
  fun aggregate(): Int
}

@WorkflowInterface
interface ShutdownWorkflow {
  @WorkflowMethod
  fun execute(heartbeats: Boolean): Int
}

class ShutdownWorkflowImpl : ShutdownWorkflow {
  override fun execute(heartbeats: Boolean): Int = Workflow.newActivityStub(
    ShutdownAggregation::class.java,
    ActivityOptions.newBuilder()
      .setTaskQueue("shutdown-activity")
      .setStartToCloseTimeout(Duration.ofMinutes(1))
      .setHeartbeatTimeout(if (heartbeats) Duration.ofSeconds(1) else Duration.ofMinutes(10))
      .build(),
  ).aggregate()
}

class WorkerServiceShutdownTest {
  @ParameterizedTest
  @ValueSource(booleans = [false, true])
  fun `draining worker reports in-flight aggregation without waiting for a timeout`(heartbeats: Boolean) {
    val port = ServerSocket(0).use { it.localPort }
    TestServer.createPortBoundServer(port).use {
      TestWorkflowEnvironment.newInstance(
        TestEnvironmentOptions.newBuilder()
          .setUseExternalService(true)
          .setTarget("127.0.0.1:$port")
          .setWorkflowClientOptions(WorkflowClientOptions.newBuilder().setNamespace("default").build())
          .build(),
      ).use { env ->
        env.newWorker("shutdown-workflow").registerWorkflowImplementationTypes(ShutdownWorkflowImpl::class.java)
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val attempts = AtomicInteger()
        val service = object : WorkerService(
          "ShutdownTest", 0, "127.0.0.1:$port", "shutdown-activity", TlsContext.DISABLED,
          LoggerFactory.getLogger(WorkerServiceShutdownTest::class.java),
        ) {
          override fun Application.httpRoutes() = Unit
          override fun temporalJobs(worker: Worker) {
            worker.registerActivitiesImplementations(object : ShutdownAggregation {
              override fun aggregate(): Int {
                val aggregate = {
                  attempts.incrementAndGet()
                  started.countDown()
                  check(finish.await(5, TimeUnit.SECONDS))
                  42
                }
                return if (heartbeats) withActivityHeartbeat { aggregate() } else aggregate()
              }
            })
          }
        }
        env.start()
        service.start()
        val workflow = env.workflowClient.newWorkflowStub(
          ShutdownWorkflow::class.java,
          WorkflowOptions.newBuilder().setTaskQueue("shutdown-workflow").build(),
        )
        val result = WorkflowClient.execute<Int> { workflow.execute(heartbeats) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val stopping = CompletableFuture.runAsync(service::close)
        try {
          Thread.sleep(if (heartbeats) 1200 else 300)
          finish.countDown()
          assertEquals(42, result.get(3, TimeUnit.SECONDS))
          stopping.get(15, TimeUnit.SECONDS)
          assertEquals(1, attempts.get())
        } finally {
          finish.countDown()
          stopping.get(15, TimeUnit.SECONDS)
        }
      }
    }
  }
}
