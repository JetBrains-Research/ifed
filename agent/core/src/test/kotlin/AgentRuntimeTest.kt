package org.jetbrains.ifed.agent.core

import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AgentAssignment
import org.jetbrains.ifed.assigner.api.http.AgentProposalDecision
import org.jetbrains.ifed.assigner.api.http.AgentProposalUpload
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.assigner.client.AssignerClient
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.EngineCapabilities
import org.jetbrains.ifed.common.types.HardwareCapabilities
import org.jetbrains.ifed.common.types.SystemCapabilities
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.common.types.DataAvailabilityPolicy
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.Version
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.test.assertEquals

class AgentRuntimeTest {

  @TempDir
  lateinit var tempDir: Path

  @AfterEach
  fun cleanup() {
    clearAllMocks()
  }

  @Test
  fun `start launches background job`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val assignCalled = CompletableDeferred<Unit>()

    coEvery { assigner.assign(any()) } coAnswers {
      assignCalled.complete(Unit)
      delay(1000)
      AgentAssignment("agent-1", emptyList())
    }

    val (runtime, _) = createRuntime(assigner = assigner)
    runtime.start()

    assignCalled.await()
    runtime.stop()

    coVerify(atLeast = 1) { assigner.assign(any()) }
  }

  @Test
  fun `close stops runtime and closes history`() = runTest {
    val history = mockk<TaskHistory>(relaxed = true)
    val assigner = mockk<AssignerClient>()
    coEvery { assigner.assign(any()) } returns AgentAssignment("agent-1", emptyList())

    val (runtime, _) = createRuntime(assigner = assigner, history = history)
    runtime.start()
    delay(50)

    runtime.close()

    verify { history.close() }
  }

  @Test
  fun `runtime processes assignment delay`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val assignCalled = CompletableDeferred<Unit>()

    coEvery { assigner.assign(any()) } coAnswers {
      assignCalled.complete(Unit)
      AgentAssignment("agent-1", emptyList())
    }

    val (runtime, _) = createRuntime(assigner = assigner)
    runtime.start()

    // Wait for the assign to actually be called
    assignCalled.await()

    runtime.stop()

    coVerify(atLeast = 1) { assigner.assign(any()) }
  }

  @Test
  fun `runtime respects system load detector`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val supervisor = mockk<SystemLoadDetector>()
    val roundStarted = CompletableDeferred<Unit>()
    val highLoadDetected = CompletableDeferred<Unit>()

    coEvery { assigner.assign(any()) } coAnswers {
      roundStarted.complete(Unit)
      delay(500) // Long-running round
      AgentAssignment("agent-1", emptyList())
    }

    coEvery { supervisor.waitForHighLoad() } coAnswers {
      delay(100) // Simulate a high load after 100ms
      highLoadDetected.complete(Unit)
    }
    coEvery { supervisor.waitForLowLoad() } coAnswers {
      delay(50)
    }

    val (runtime, _) = createRuntime(assigner = assigner, supervisor = supervisor)
    runtime.start()

    roundStarted.await()
    highLoadDetected.await()

    runtime.stop()

    coVerify(atLeast = 1) { supervisor.waitForHighLoad() }
  }

  @Test
  fun `full task execution pipeline with successful submission`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val executor = mockk<TaskExecutor>()
    val history = mockk<TaskHistory>(relaxed = true)
    val taskCompleted = CompletableDeferred<Unit>()

    val task = createTestTask(taskId = "task-1", iterationNumber = 1)
    val resultPath = java.nio.file.Files.createTempFile("test-result", ".zip")
    resultPath.toFile().writeText("test result")

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment(agentId = "agent-1", tasks = listOf(task))
      } else {
        // After the first task completes, return an empty assignment to keep runtime alive until we stop it
        delay(1000)
        AgentAssignment(agentId = "agent-1", tasks = emptyList())
      }
    }

    coEvery { executor.start() } just Runs
    val warning = org.jetbrains.ifed.engine.api.common.ExecutionWarning(
      org.jetbrains.ifed.engine.api.common.WarningReason.MPS_PRECISION_REDUCED,
      org.jetbrains.ifed.engine.api.common.ExecutionStage.TRAINING, null)
    coEvery { executor.execute(task, any(), any()) } returns resultOwner(resultPath).also { it.warnings = listOf(warning) }

    coEvery { assigner.propose(any()) } returns AgentProposalDecision(
      agentId = "agent-1",
      iterationId = task.iterationId,
      upload = AgentProposalUpload(
        path = "state-1",
        storage = task.storage
      )
    )

    coEvery { assigner.submit(any()) } coAnswers {
      taskCompleted.complete(Unit)
      true
    }

    val (runtime, _) = createRuntime(assigner = assigner, executor = executor, history = history)
    runtime.start()

    taskCompleted.await()
    runtime.stop()

    coVerify { executor.execute(task, any(), any()) }
    coVerify { assigner.propose(match { it.iterationId == task.iterationId }) }
    coVerify { assigner.submit(match { it.iterationId == task.iterationId && it.warnings == listOf(warning) }) }
    coVerify { history.append(match { it.taskId == "task-1" && it.iterationNumber == 1L && it.type == TaskEventType.SUCCESS }) }
  }

  @Test
  fun `task execution with declined proposal does not submit`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val executor = mockk<TaskExecutor>()
    val history = mockk<TaskHistory>(relaxed = true)
    val proposalDeclined = CompletableDeferred<Unit>()

    val task = createTestTask(taskId = "task-2", iterationNumber = 2)
    val resultPath = java.nio.file.Files.createTempFile("test-result", ".zip")
    resultPath.toFile().writeText("test result")

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment(agentId = "agent-1", tasks = listOf(task))
      } else {
        delay(1000)
        AgentAssignment(agentId = "agent-1", tasks = emptyList())
      }
    }

    coEvery { executor.start() } just Runs
    coEvery { executor.execute(task, any(), any()) } returns resultOwner(resultPath)

    coEvery { assigner.propose(any()) } coAnswers {
      proposalDeclined.complete(Unit)
      AgentProposalDecision(
        agentId = "agent-1",
        iterationId = task.iterationId,
        upload = null
      )
    }

    val (runtime, _) = createRuntime(assigner = assigner, executor = executor, history = history)
    runtime.start()

    proposalDeclined.await()
    runtime.stop()

    coVerify { executor.execute(task, any(), any()) }
    coVerify { assigner.propose(match { it.iterationId == task.iterationId }) }
    coVerify(exactly = 0) { assigner.submit(any()) }
    coVerify(exactly = 0) { history.append(any()) }
  }

  @Test
  fun `dataAvailability policy filters tasks with insufficient data`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val datasets = mockk<DatasetStorage>()
    val datasetReader = mockk<org.jetbrains.ifed.dataset.api.DatasetReader>(relaxed = true)
    val filteringCompleted = CompletableDeferred<Unit>()

    val datasetRef = "Dataset1"
    val task = createTestTask(
      taskId = "task-3",
      policy = ComputationPolicy(
        dataAvailability = listOf(
          DataAvailabilityPolicy(
            dataset = datasetRef,
            version = "v1",
            minCount = 10,
            fields = emptyMap(),
            slice = null,
          )
        ),
        assignSeparation = AssignSeparationPolicy(0),
        require = Requirements(),
      )
    )

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment("agent-1", listOf(task))
      } else {
        delay(1000)
        AgentAssignment("agent-1", emptyList())
      }
    }

    coEvery { datasetReader.count() } coAnswers {
      filteringCompleted.complete(Unit)
      5
    }
    every { datasets.openToRead(match { it.name == datasetRef }) } returns datasetReader
    every { datasets.openToWrite(any()) } returns mockk(relaxed = true)

    val executor = mockk<TaskExecutor>()
    coEvery { executor.start() } just Runs
    val (runtime, _) = createRuntime(assigner = assigner, executor = executor, datasets = datasets)
    every { datasets.list() } returns listOf(DatasetMetadata(
      DatasetIdentity(datasetRef, "v1"), RetentionPolicy(), emptyMap(),
    ))
    runtime.start()

    filteringCompleted.await()
    delay(50) // Give time for filtering to complete
    runtime.stop()

    coVerify(exactly = 0) { executor.execute(any(), any(), any()) }
  }

  @Test
  fun `dataAvailability policy allows tasks with sufficient data`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val executor = mockk<TaskExecutor>()
    val datasets = mockk<DatasetStorage>()
    val datasetReader = mockk<org.jetbrains.ifed.dataset.api.DatasetReader>(relaxed = true)
    val executeCalled = CompletableDeferred<Unit>()

    val datasetRef = "Dataset1"
    val task = createTestTask(
      taskId = "task-4",
      policy = ComputationPolicy(
        dataAvailability = listOf(
          DataAvailabilityPolicy(
            dataset = datasetRef,
            version = "v1",
            minCount = 10,
            fields = emptyMap(),
            slice = null,
          )
        ),
        assignSeparation = AssignSeparationPolicy(0),
        require = Requirements(),
      )
    )

    val resultPath = java.nio.file.Files.createTempFile("test-result", ".zip")

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment("agent-1", listOf(task))
      } else {
        delay(1000)
        AgentAssignment("agent-1", emptyList())
      }
    }

    coEvery { datasetReader.count() } returns 15
    every { datasets.openToRead(match { it.name == datasetRef }) } returns datasetReader
    every { datasets.openToWrite(any()) } returns mockk(relaxed = true)

    coEvery { executor.start() } just Runs
    coEvery { executor.execute(task, any(), any()) } coAnswers {
      executeCalled.complete(Unit)
      resultOwner(resultPath)
    }

    coEvery { assigner.propose(any()) } returns AgentProposalDecision("agent-1", task.iterationId, null)

    val (runtime, _) = createRuntime(assigner = assigner, executor = executor, datasets = datasets)
    every { datasets.list() } returns listOf(DatasetMetadata(
      DatasetIdentity(datasetRef, "v1"), RetentionPolicy(), emptyMap(),
    ))
    runtime.start()

    executeCalled.await()
    runtime.stop()

    coVerify { executor.execute(task, any(), any()) }
  }

  @Test
  fun `assignSeparation policy filters tasks too close to previous iteration`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val executor = mockk<TaskExecutor>()
    val history = mockk<TaskHistory>()
    val historyChecked = CompletableDeferred<Unit>()

    val task = createTestTask(
      taskId = "task-5",
      iterationNumber = 10,
      policy = ComputationPolicy(
        dataAvailability = emptyList(),
        assignSeparation = AssignSeparationPolicy(
          iterationDelta = 5
        ),
        require = Requirements(),
      )
    )

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment("agent-1", listOf(task))
      } else {
        delay(1000)
        AgentAssignment("agent-1", emptyList())
      }
    }

    coEvery { history.hasFailure(any()) } returns false
    coEvery { history.findIteration("task-5") } coAnswers {
      historyChecked.complete(Unit)
      8L
    }
    coEvery { history.append(any()) } returns Unit
    every { history.close() } returns Unit

    coEvery { executor.start() } just Runs
    val (runtime, _) = createRuntime(assigner = assigner, executor = executor, history = history)
    runtime.start()

    historyChecked.await()
    delay(50) // Give time for filtering to complete
    runtime.stop()

    coVerify(exactly = 0) { executor.execute(any(), any(), any()) }
  }

  @Test
  fun `assignSeparation policy allows tasks far enough from previous iteration`() =
    runTest(timeout = 60.seconds) {
      val assigner = mockk<AssignerClient>()
      val executor = mockk<TaskExecutor>()
      val history = mockk<TaskHistory>()
      val executeCalled = CompletableDeferred<Unit>()

      val task = createTestTask(
        taskId = "task-6",
        iterationNumber = 20,
        policy = ComputationPolicy(
          dataAvailability = emptyList(),
          assignSeparation = AssignSeparationPolicy(
            iterationDelta = 5
          ),
          require = Requirements(),
        )
      )

      val resultPath = java.nio.file.Files.createTempFile("test-result", ".zip")

      var assignCallCount = 0
      coEvery { assigner.assign(any()) } coAnswers {
        assignCallCount++
        if (assignCallCount == 1) {
          AgentAssignment("agent-1", listOf(task))
        } else {
          delay(1000)
          AgentAssignment("agent-1", emptyList())
        }
      }

      coEvery { history.hasFailure(any()) } returns false
      coEvery { history.findIteration("task-6") } returns 10L
      coEvery { history.append(any()) } returns Unit
      every { history.close() } returns Unit

      coEvery { executor.start() } just Runs
      coEvery { executor.execute(task, any(), any()) } coAnswers {
        executeCalled.complete(Unit)
        resultOwner(resultPath)
      }

      coEvery { assigner.propose(any()) } returns AgentProposalDecision("agent-1", task.iterationId, null)

      val (runtime, _) = createRuntime(assigner = assigner, executor = executor, history = history)
      runtime.start()

      executeCalled.await()
      runtime.stop()

      coVerify { executor.execute(task, any(), any()) }
    }

  @Test
  fun `high load cancels running task execution`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val executor = mockk<TaskExecutor>()
    val supervisor = mockk<SystemLoadDetector>()
    val executionStarted = CompletableDeferred<Unit>()
    val executionCancelled = CompletableDeferred<Unit>()

    val task = createTestTask(taskId = "task-cancel")

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment("agent-1", listOf(task))
      } else {
        delay(10000)
        AgentAssignment("agent-1", emptyList())
      }
    }

    coEvery { executor.start() } just Runs
    coEvery { executor.execute(task, any(), any()) } coAnswers {
      executionStarted.complete(Unit)
      suspendCancellableCoroutine { it.invokeOnCancellation { executionCancelled.complete(Unit) } }
    }

    coEvery { supervisor.waitForHighLoad() } coAnswers {
      executionStarted.await()
    }
    coEvery { supervisor.waitForLowLoad() } coAnswers {
      delay(50)
    }

    val (runtime, _) = createRuntime(assigner = assigner, executor = executor, supervisor = supervisor)
    runtime.start()

    executionCancelled.await()
    runtime.stop()
  }

  @Test
  fun `execution failure records failure in history`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val executor = mockk<TaskExecutor>()
    val history = mockk<TaskHistory>(relaxed = true)
    val failureRecorded = CompletableDeferred<Unit>()

    val task = createTestTask(taskId = "task-fail", iterationNumber = 1)

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment("agent-1", listOf(task))
      } else {
        delay(1000)
        AgentAssignment("agent-1", emptyList())
      }
    }

    coEvery { executor.start() } just Runs
    coEvery { executor.execute(task, any(), any()) } throws RuntimeException("execution failed")

    coEvery { history.append(match { it.type == TaskEventType.FAILURE }) } coAnswers {
      failureRecorded.complete(Unit)
    }

    val (runtime, _) = createRuntime(assigner = assigner, executor = executor, history = history)
    runtime.start()

    failureRecorded.await()
    runtime.stop()

    coVerify { history.append(match { it.taskId == "task-fail" && it.iterationId == task.iterationId && it.type == TaskEventType.FAILURE }) }
  }

  @Test
  fun `propose failure records failure in history`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val executor = mockk<TaskExecutor>()
    val history = mockk<TaskHistory>(relaxed = true)
    val failureRecorded = CompletableDeferred<Unit>()

    val task = createTestTask(taskId = "task-propose-fail", iterationNumber = 1)
    val resultPath = java.nio.file.Files.createTempFile("test-result", ".zip")
    resultPath.toFile().writeText("test result")

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment("agent-1", listOf(task))
      } else {
        delay(1000)
        AgentAssignment("agent-1", emptyList())
      }
    }

    coEvery { executor.start() } just Runs
    coEvery { executor.execute(task, any(), any()) } returns resultOwner(resultPath)
    coEvery { assigner.propose(any()) } throws RuntimeException("propose failed")

    coEvery { history.append(match { it.type == TaskEventType.FAILURE }) } coAnswers {
      failureRecorded.complete(Unit)
    }

    val (runtime, _) = createRuntime(assigner = assigner, executor = executor, history = history)
    runtime.start()

    failureRecorded.await()
    runtime.stop()

    coVerify { history.append(match { it.taskId == "task-propose-fail" && it.type == TaskEventType.FAILURE }) }
  }

  @Test
  fun `previously failed task is skipped`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val executor = mockk<TaskExecutor>()
    val history = mockk<TaskHistory>()
    val filterChecked = CompletableDeferred<Unit>()

    val task = createTestTask(taskId = "task-skip", iterationNumber = 1)

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment("agent-1", listOf(task))
      } else {
        delay(1000)
        AgentAssignment("agent-1", emptyList())
      }
    }

    coEvery { history.hasFailure(task.iterationId) } coAnswers {
      filterChecked.complete(Unit)
      true
    }
    coEvery { history.append(any()) } returns Unit
    every { history.close() } returns Unit

    coEvery { executor.start() } just Runs
    val (runtime, _) = createRuntime(assigner = assigner, executor = executor, history = history)
    runtime.start()

    filterChecked.await()
    delay(50)
    runtime.stop()

    coVerify(exactly = 0) { executor.execute(any(), any(), any()) }
  }

  @Test
  fun `different iteration of same task is accepted after failure on previous`() =
    runTest(timeout = 60.seconds) {
      val assigner = mockk<AssignerClient>()
      val executor = mockk<TaskExecutor>()
      val history = mockk<TaskHistory>(relaxed = true)
      val executeCalled = CompletableDeferred<Unit>()

      val failedTask = createTestTask(taskId = "task-x", iterationNumber = 1)
      val newTask = createTestTask(taskId = "task-x", iterationNumber = 2)

      // The first iteration failed, the second did not
      coEvery { history.hasFailure(failedTask.iterationId) } returns true
      coEvery { history.hasFailure(newTask.iterationId) } returns false

      val resultPath = java.nio.file.Files.createTempFile("test-result", ".zip")

      var assignCallCount = 0
      coEvery { assigner.assign(any()) } coAnswers {
        assignCallCount++
        if (assignCallCount == 1) {
          AgentAssignment("agent-1", listOf(failedTask, newTask))
        } else {
          delay(1000)
          AgentAssignment("agent-1", emptyList())
        }
      }

      coEvery { executor.start() } just Runs
      coEvery { executor.execute(newTask, any(), any()) } coAnswers {
        executeCalled.complete(Unit)
        resultOwner(resultPath)
      }
      coEvery { assigner.propose(any()) } returns AgentProposalDecision("agent-1", newTask.iterationId, null)

      val (runtime, _) = createRuntime(assigner = assigner, executor = executor, history = history)
      runtime.start()

      executeCalled.await()
      runtime.stop()

      // newTask was executed, failedTask was not
      coVerify { executor.execute(newTask, any(), any()) }
      coVerify(exactly = 0) { executor.execute(failedTask, any(), any()) }
    }

  @Test
  fun `null version resolves to compatible versions by field-set`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val executor = mockk<TaskExecutor>()
    val datasets = mockk<DatasetStorage>(relaxed = true)
    val datasetReader = mockk<org.jetbrains.ifed.dataset.api.DatasetReader>(relaxed = true)
    val executeCalled = CompletableDeferred<Unit>()

    val task = createTestTask(
      taskId = "task-resolve",
      policy = ComputationPolicy(
        dataAvailability = listOf(
          DataAvailabilityPolicy(
            dataset = "Train",
            version = null,
            minCount = 1,
            fields = mapOf("x" to "kotlin.Double", "y" to "kotlin.Double"),
            slice = null,
          )
        ),
        assignSeparation = AssignSeparationPolicy(0),
        require = Requirements(),
      )
    )

    val resultPath = java.nio.file.Files.createTempFile("test-result", ".zip")

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment("agent-1", listOf(task))
      } else {
        delay(1000)
        AgentAssignment("agent-1", emptyList())
      }
    }

    coEvery { datasetReader.count() } returns 5
    every { datasets.openToRead(any()) } returns datasetReader

    coEvery { executor.start() } just Runs
    coEvery { executor.execute(task, any(), any()) } coAnswers {
      executeCalled.complete(Unit)
      resultOwner(resultPath)
    }
    coEvery { assigner.propose(any()) } returns AgentProposalDecision("agent-1", task.iterationId, null)

    val (runtime, _) = createRuntime(assigner = assigner, executor = executor, datasets = datasets)
    // Override list() after createRuntime (which sets it to emptyList)
    every { datasets.list() } returns listOf(
      DatasetMetadata(DatasetIdentity("Train", "v1"), RetentionPolicy(), mapOf("x" to "kotlin.Double", "y" to "kotlin.Double", "z" to "kotlin.Double")),
      DatasetMetadata(DatasetIdentity("Train", "v2"), RetentionPolicy(), mapOf("x" to "kotlin.Double", "y" to "kotlin.Double")),
      DatasetMetadata(DatasetIdentity("Train", "v3"), RetentionPolicy(), mapOf("x" to "kotlin.Double")), // missing "y"
    )
    runtime.start()

    executeCalled.await()
    runtime.stop()

    // Should resolve to v1 and v2 (both have x + y), not v3
    coVerify {
      executor.execute(task, match {
        val versions = it["Train"] ?: return@match false
        versions.containsAll(listOf("v1", "v2")) && !versions.contains("v3")
      }, any())
    }
  }

  @Test
  fun `null version with no compatible versions filters task`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val executor = mockk<TaskExecutor>()
    val datasets = mockk<DatasetStorage>(relaxed = true)
    val roundDone = CompletableDeferred<Unit>()

    val task = createTestTask(
      taskId = "task-no-compat",
      policy = ComputationPolicy(
        dataAvailability = listOf(
          DataAvailabilityPolicy(
            dataset = "Train",
            version = null,
            minCount = 1,
            fields = mapOf("x" to "kotlin.Double", "y" to "kotlin.Double", "z" to "kotlin.Double"),
            slice = null,
          )
        ),
        assignSeparation = AssignSeparationPolicy(0),
        require = Requirements(),
      )
    )

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment("agent-1", listOf(task))
      } else {
        roundDone.complete(Unit)
        delay(1000)
        AgentAssignment("agent-1", emptyList())
      }
    }

    coEvery { executor.start() } just Runs
    val (runtime, _) = createRuntime(assigner = assigner, executor = executor, datasets = datasets)
    // No version has all three fields
    every { datasets.list() } returns listOf(
      DatasetMetadata(DatasetIdentity("Train", "v1"), RetentionPolicy(), mapOf("x" to "kotlin.Double", "y" to "kotlin.Double")),
      DatasetMetadata(DatasetIdentity("Train", "v2"), RetentionPolicy(), mapOf("x" to "kotlin.Double")),
    )
    runtime.start()

    roundDone.await()
    delay(50)
    runtime.stop()

    coVerify(exactly = 0) { executor.execute(any(), any(), any()) }
  }

  @Test
  fun `multiple compatible versions sum counts for minCount check`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val executor = mockk<TaskExecutor>(relaxed = true)
    val datasets = mockk<DatasetStorage>(relaxed = true)
    val executeCalled = CompletableDeferred<Unit>()

    val task = createTestTask(
      taskId = "task-sum",
      policy = ComputationPolicy(
        dataAvailability = listOf(
          DataAvailabilityPolicy(
            dataset = "Train",
            version = null,
            minCount = 10,
            fields = mapOf("x" to "kotlin.Double"),
            slice = null,
          )
        ),
        assignSeparation = AssignSeparationPolicy(0),
        require = Requirements(),
      )
    )

    val resultPath = java.nio.file.Files.createTempFile("test-result", ".zip")

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment("agent-1", listOf(task))
      } else {
        delay(1000)
        AgentAssignment("agent-1", emptyList())
      }
    }

    // Each version has 6 records, total = 12 >= minCount of 10
    val readerV1 = mockk<org.jetbrains.ifed.dataset.api.DatasetReader>(relaxed = true)
    coEvery { readerV1.count() } returns 6
    val readerV2 = mockk<org.jetbrains.ifed.dataset.api.DatasetReader>(relaxed = true)
    coEvery { readerV2.count() } returns 6
    every { datasets.openToRead(DatasetIdentity("Train", "v1")) } returns readerV1
    every { datasets.openToRead(DatasetIdentity("Train", "v2")) } returns readerV2

    coEvery { executor.execute(any(), any(), any()) } coAnswers {
      executeCalled.complete(Unit)
      resultOwner(resultPath)
    }
    coEvery { assigner.propose(any()) } returns AgentProposalDecision("agent-1", task.iterationId, null)

    val (runtime, _) = createRuntime(assigner = assigner, executor = executor, datasets = datasets)
    every { datasets.list() } returns listOf(
      DatasetMetadata(DatasetIdentity("Train", "v1"), RetentionPolicy(), mapOf("x" to "kotlin.Double", "y" to "kotlin.Double")),
      DatasetMetadata(DatasetIdentity("Train", "v2"), RetentionPolicy(), mapOf("x" to "kotlin.Double")),
    )
    runtime.start()

    executeCalled.await()
    runtime.stop()

    coVerify { executor.execute(task, any(), any()) }
  }

  @Test
  fun `multiple versions insufficient total count filters task`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val executor = mockk<TaskExecutor>()
    val datasets = mockk<DatasetStorage>(relaxed = true)
    val filteringCompleted = CompletableDeferred<Unit>()

    val task = createTestTask(
      taskId = "task-sum-fail",
      policy = ComputationPolicy(
        dataAvailability = listOf(
          DataAvailabilityPolicy(
            dataset = "Train",
            version = null,
            minCount = 20,
            fields = mapOf("x" to "kotlin.Double"),
            slice = null,
          )
        ),
        assignSeparation = AssignSeparationPolicy(0),
        require = Requirements(),
      )
    )

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment("agent-1", listOf(task))
      } else {
        delay(1000)
        AgentAssignment("agent-1", emptyList())
      }
    }

    // Each version has 6 records, total = 12 < minCount of 20
    val readerV1 = mockk<org.jetbrains.ifed.dataset.api.DatasetReader>(relaxed = true)
    coEvery { readerV1.count() } returns 6
    val readerV2 = mockk<org.jetbrains.ifed.dataset.api.DatasetReader>(relaxed = true)
    coEvery { readerV2.count() } coAnswers {
      filteringCompleted.complete(Unit)
      6
    }
    every { datasets.openToRead(DatasetIdentity("Train", "v1")) } returns readerV1
    every { datasets.openToRead(DatasetIdentity("Train", "v2")) } returns readerV2

    coEvery { executor.start() } just Runs
    val (runtime, _) = createRuntime(assigner = assigner, executor = executor, datasets = datasets)
    every { datasets.list() } returns listOf(
      DatasetMetadata(DatasetIdentity("Train", "v1"), RetentionPolicy(), mapOf("x" to "kotlin.Double", "y" to "kotlin.Double")),
      DatasetMetadata(DatasetIdentity("Train", "v2"), RetentionPolicy(), mapOf("x" to "kotlin.Double")),
    )
    runtime.start()

    filteringCompleted.await()
    delay(50)
    runtime.stop()

    coVerify(exactly = 0) { executor.execute(any(), any(), any()) }
  }

  @Test
  fun `capability requirements matched agent capabilities accepts task`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val executor = mockk<TaskExecutor>()
    val history = mockk<TaskHistory>(relaxed = true)
    val executeCalled = CompletableDeferred<Unit>()

    val task = createTestTask(
      taskId = "task-cap-match",
      policy = ComputationPolicy(
        dataAvailability = emptyList(),
        assignSeparation = AssignSeparationPolicy(0),
        require = Requirements(memoryMb = 4096),
      )
    )

    val resultPath = java.nio.file.Files.createTempFile("test-result", ".zip")

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment("agent-1", listOf(task))
      } else {
        delay(1000)
        AgentAssignment("agent-1", emptyList())
      }
    }

    coEvery { executor.start() } just Runs
    coEvery { executor.execute(task, any(), any()) } coAnswers {
      executeCalled.complete(Unit)
      resultOwner(resultPath)
    }
    coEvery { assigner.propose(any()) } returns AgentProposalDecision("agent-1", task.iterationId, null)

    // Agent reports 8192 MB of memory — satisfies GTE 4096
    val (runtime, _) = createRuntime(
      assigner = assigner,
      executor = executor,
      history = history,
      capabilities = Capabilities(
        system = SystemCapabilities(os = "linux", arch = "amd64"),
        hardware = HardwareCapabilities(cpuCount = 2, memoryMb = 8192, gpu = false),
        engine = EngineCapabilities(pytorch = false),
      ),
    )
    runtime.start()

    executeCalled.await()
    runtime.stop()

    coVerify { executor.execute(task, any(), any()) }
  }

  @Test
  fun `capability requirements unmatched agent capabilities rejects task`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val executor = mockk<TaskExecutor>()
    val history = mockk<TaskHistory>(relaxed = true)
    val filteringCompleted = CompletableDeferred<Unit>()

    val task = createTestTask(
      taskId = "task-cap-reject",
      policy = ComputationPolicy(
        dataAvailability = emptyList(),
        assignSeparation = AssignSeparationPolicy(0),
        require = Requirements(gpu = true),
      )
    )

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment("agent-1", listOf(task))
      } else {
        filteringCompleted.complete(Unit)
        delay(1000)
        AgentAssignment("agent-1", emptyList())
      }
    }

    coEvery { executor.start() } just Runs

    // Agent does not report gpu capability at all — does not satisfy PRESENT
    val (runtime, _) = createRuntime(
      assigner = assigner,
      executor = executor,
      history = history,
    )
    runtime.start()

    filteringCompleted.await()
    delay(50)
    runtime.stop()

    coVerify(exactly = 0) { executor.execute(any(), any(), any()) }
  }

  @Test
  fun `no capability requirements task accepted by agent with no capabilities`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val executor = mockk<TaskExecutor>()
    val history = mockk<TaskHistory>(relaxed = true)
    val executeCalled = CompletableDeferred<Unit>()

    val task = createTestTask(
      taskId = "task-no-cap-reqs",
      policy = ComputationPolicy(
        dataAvailability = emptyList(),
        assignSeparation = AssignSeparationPolicy(0),
        require = Requirements(),
      )
    )

    val resultPath = java.nio.file.Files.createTempFile("test-result", ".zip")

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment("agent-1", listOf(task))
      } else {
        delay(1000)
        AgentAssignment("agent-1", emptyList())
      }
    }

    coEvery { executor.start() } just Runs
    coEvery { executor.execute(task, any(), any()) } coAnswers {
      executeCalled.complete(Unit)
      resultOwner(resultPath)
    }
    coEvery { assigner.propose(any()) } returns AgentProposalDecision("agent-1", task.iterationId, null)

    // Agent reports zero capabilities — task has no requirements so it must still be accepted
    val (runtime, _) = createRuntime(
      assigner = assigner,
      executor = executor,
      history = history,
    )
    runtime.start()

    executeCalled.await()
    runtime.stop()

    coVerify { executor.execute(task, any(), any()) }
  }

  @Test
  fun `capabilities are forwarded in assign request`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val assignCalled = CompletableDeferred<Unit>()

    coEvery { assigner.assign(any()) } coAnswers {
      assignCalled.complete(Unit)
      delay(1000)
      AgentAssignment("agent-1", emptyList())
    }

    val agentCapabilities = Capabilities(
      system = SystemCapabilities(os = "linux", arch = "amd64"),
      hardware = HardwareCapabilities(cpuCount = 8, memoryMb = 16384, gpu = false),
      engine = EngineCapabilities(pytorch = false),
    )
    val (runtime, _) = createRuntime(assigner = assigner, capabilities = agentCapabilities)
    runtime.start()

    assignCalled.await()
    runtime.stop()

    coVerify {
      assigner.assign(
        match { req ->
          req.capabilities == agentCapabilities
        }
      )
    }
  }

  @Test
  fun `internal double-underscore datasets are excluded from reported descriptors`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val datasets = mockk<DatasetStorage>(relaxed = true)
    val assignCalled = CompletableDeferred<Unit>()

    coEvery { assigner.assign(any()) } coAnswers {
      assignCalled.complete(Unit)
      delay(1000)
      AgentAssignment("agent-1", emptyList())
    }

    val (runtime, _) = createRuntime(assigner = assigner, datasets = datasets)
    every { datasets.list() } returns listOf(
      DatasetMetadata(DatasetIdentity("Iris", "v1"), RetentionPolicy(), mapOf("x" to "kotlin.Double")),
      DatasetMetadata(DatasetIdentity("__history__", "v1"), RetentionPolicy(), mapOf("y" to "kotlin.Long")),
    )
    runtime.start()

    assignCalled.await()
    runtime.stop()

    coVerify {
      assigner.assign(
        match { req ->
          req.datasets.any { it.name == "Iris" } && req.datasets.none { it.name == "__history__" }
        }
      )
    }
  }

  @Test
  fun `multiple capability requirements all must match for task acceptance`() = runTest(timeout = 60.seconds) {
    val assigner = mockk<AssignerClient>()
    val executor = mockk<TaskExecutor>()
    val history = mockk<TaskHistory>(relaxed = true)
    val filteringCompleted = CompletableDeferred<Unit>()

    val task = createTestTask(
      taskId = "task-multi-cap-reject",
      policy = ComputationPolicy(
        dataAvailability = emptyList(),
        assignSeparation = AssignSeparationPolicy(0),
        require = Requirements(memoryMb = 4096, gpu = true),
      )
    )

    var assignCallCount = 0
    coEvery { assigner.assign(any()) } coAnswers {
      assignCallCount++
      if (assignCallCount == 1) {
        AgentAssignment("agent-1", listOf(task))
      } else {
        filteringCompleted.complete(Unit)
        delay(1000)
        AgentAssignment("agent-1", emptyList())
      }
    }

    coEvery { executor.start() } just Runs

    // Agent satisfies the memory requirement but not gpu — both must match, so task is rejected
    val (runtime, _) = createRuntime(
      assigner = assigner,
      executor = executor,
      history = history,
      capabilities = Capabilities(
        system = SystemCapabilities(os = "linux", arch = "amd64"),
        hardware = HardwareCapabilities(cpuCount = 2, memoryMb = 8192, gpu = false),
        engine = EngineCapabilities(pytorch = false),
      ),
    )
    runtime.start()

    filteringCompleted.await()
    delay(50)
    runtime.stop()

    coVerify(exactly = 0) { executor.execute(any(), any(), any()) }
  }

  @Test
  fun `resolution excludes incompatible types and counts only matching versions`() = runTest {
    checkSelection(mapOf("x" to "float32"), null, 10,
      listOf("v1", "v2"), listOf("v1", "v2"))
  }

  @Test
  fun `incompatible rows cannot satisfy minCount`() = runTest {
    checkSelection(mapOf("x" to "float32"), null, 11,
      listOf("v1", "v2"), emptyList())
  }

  @Test
  fun `empty field requirements select all versions of the named dataset`() = runTest {
    checkSelection(emptyMap(), null, 1,
      listOf("v1", "v2", "text", "shaped", "missing"),
      listOf("v1", "v2", "text", "shaped", "missing"))
  }

  @Test
  fun `pinned version must exist and satisfy the required schema`() = runTest {
    checkSelection(mapOf("x" to "float32"), "v2", 1, listOf("v2"), listOf("v2"))
    checkSelection(mapOf("x" to "float32"), "text", 1, emptyList(), emptyList())
    checkSelection(emptyMap(), "absent", 0, emptyList(), emptyList())
  }

  @Test
  fun `shape selection excludes scalars and differently shaped versions`() = runTest {
    checkSelection(mapOf("x" to "float32[3]"), null, 1, listOf("shaped"), listOf("shaped"))
    checkSelection(mapOf("x" to "float32[4]"), null, 1, emptyList(), emptyList())
  }

  private suspend fun checkSelection(
    fields: Map<String, String>, version: String?, minCount: Int,
    expectedRead: List<String>, expectedExecuted: List<String>,
  ) {
    val assigner = mockk<AssignerClient>(relaxed = true)
    val executor = mockk<TaskExecutor>(relaxed = true)
    val datasets = mockk<DatasetStorage>(relaxed = true)
    val roundDone = CompletableDeferred<Unit>()
    val task = createTestTask("selection", policy = ComputationPolicy(
      listOf(DataAvailabilityPolicy("Train", version, minCount, fields, null)),
      AssignSeparationPolicy(0), Requirements(),
    ))
    var polls = 0
    coEvery { assigner.assign(any()) } coAnswers {
      if (polls++ == 0) AgentAssignment("agent-1", listOf(task)) else {
        roundDone.complete(Unit)
        suspendCancellableCoroutine { }
      }
    }
    val read = mutableListOf<String>()
    every { datasets.openToRead(any()) } answers {
      val id = firstArg<DatasetIdentity>()
      read.add(id.version)
      mockk<org.jetbrains.ifed.dataset.api.DatasetReader>(relaxed = true).also {
        coEvery { it.count() } returns 5L
      }
    }
    val executed = mutableListOf<String>()
    coEvery { executor.execute(any(), any(), any()) } coAnswers {
      executed.addAll(secondArg<Map<String, List<String>>>().getValue("Train"))
      resultOwner(java.nio.file.Files.createTempFile(tempDir, "selection", ".zip"))
    }
    coEvery { assigner.propose(any()) } returns AgentProposalDecision("agent-1", task.iterationId, null)
    val (runtime, _) = createRuntime(assigner = assigner, executor = executor, datasets = datasets)
    every { datasets.list() } returns listOf(
      DatasetMetadata(DatasetIdentity("Train", "v1"), RetentionPolicy(), mapOf("x" to "kotlin.Float")),
      DatasetMetadata(DatasetIdentity("Train", "v2"), RetentionPolicy(), mapOf("x" to "float32", "extra" to "string")),
      DatasetMetadata(DatasetIdentity("Train", "text"), RetentionPolicy(), mapOf("x" to "kotlin.String")),
      DatasetMetadata(DatasetIdentity("Train", "shaped"), RetentionPolicy(), mapOf("x" to "float32[3]")),
      DatasetMetadata(DatasetIdentity("Train", "missing"), RetentionPolicy(), mapOf("y" to "float32")),
      DatasetMetadata(DatasetIdentity("Other", "v1"), RetentionPolicy(), mapOf("x" to "float32")),
    )
    runtime.start()
    try {
      roundDone.await()
      assertEquals(expectedRead, read)
      assertEquals(expectedExecuted, executed)
      coVerify(exactly = 0) { assigner.abort(any()) }
    } finally {
      runtime.stop()
    }
  }

  private fun createRuntime(
    assigner: AssignerClient = mockk(relaxed = true),
    executor: TaskExecutor = mockk(relaxed = true),
    history: TaskHistory = mockk(relaxed = true),
    datasets: DatasetStorage = mockk(relaxed = true),
    supervisor: SystemLoadDetector = SystemLoadDetectorNoOp(),
    retryDelay: Duration = Duration.ofMillis(100),
    capabilities: Capabilities = Capabilities(
      system = SystemCapabilities(os = "linux", arch = "amd64"),
      hardware = HardwareCapabilities(cpuCount = 2, memoryMb = 512, gpu = false),
      engine = EngineCapabilities(pytorch = false),
    ),
  ): Pair<AgentRuntime, AgentRuntimeContext> {
    every { datasets.list() } returns emptyList<DatasetMetadata>()
    val ctx = AgentRuntimeContext(
      population = "test-pop",
      version = Version(major = 1, minor = 0, patch = 0),
      retryDelay = retryDelay,
      datasetRetention = RetentionPolicy(),
      capabilities = capabilities,
    )
    val runtime = AgentRuntime(ctx, assigner, executor, history, datasets, supervisor)
    return runtime to ctx
  }

  private fun createTestTask(
    taskId: String,
    iterationNumber: Long = 1L,
    policy: ComputationPolicy = ComputationPolicy(
      dataAvailability = emptyList(),
      assignSeparation = AssignSeparationPolicy(0),
      require = Requirements(),
    )
  ): AgentTask {
    return AgentTask(
      taskId = taskId,
      iterationId = "iteration-$taskId-$iterationNumber",
      iterationNumber = iterationNumber,
      population = Population(
        name = "test-pop",
        cardinality = 10,
        version = VersionRange.of("1.0.0")
      ),
      engine = ComputationEngine(type = org.jetbrains.ifed.engine.api.common.ExecutionEngineType.KOTLIN),
      policy = policy,
      plan = ArtifactReference(path = "plan-ref", checksum = "checksum-plan"),
      state = ArtifactReference(path = "source-ref", checksum = "checksum-source"),
      storage = ArtifactStorageSpec.Fs(rootDir = tempDir),
    )
  }
}
