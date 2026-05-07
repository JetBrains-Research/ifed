package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.time.Duration.Companion.days
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TaskHistoryTest {

  private fun createHistory(appDir: Path): TaskHistoryStorage {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datastoreDir = appDir))
    return TaskHistoryStorage(storage, RetentionPolicy())
  }

  @Test
  fun `find returns last iteration for task with multiple events`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 1,
          iterationId = "iter-1",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 2,
          iterationId = "iter-2",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 3,
          iterationId = "iter-3",
          type = TaskEventType.SUCCESS
        )
      )

      val result = history.findIteration("task-1")
      assertEquals(3, result)
    }
  }

  @Test
  fun `multiple tasks can be stored and retrieved independently`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 10,
          iterationId = "iter-1",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-2",
          iterationNumber = 20,
          iterationId = "iter-2",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 30,
          iterationId = "iter-3",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-3",
          iterationNumber = 40,
          iterationId = "iter-4",
          type = TaskEventType.SUCCESS
        )
      )

      assertEquals(30, history.findIteration("task-1"))
      assertEquals(20, history.findIteration("task-2"))
      assertEquals(40, history.findIteration("task-3"))
    }
  }

  @Test
  fun `findIteration returns null for non-existent task in empty queue`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      assertNull(history.findIteration("any-task"))
    }
  }

  @Test
  fun `history persists across reopening`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 100,
          iterationId = "iter-1",
          type = TaskEventType.SUCCESS
        )
      )
    }

    createHistory(tempDir).use { history ->
      val result = history.findIteration("task-1")
      assertEquals(100, result)
    }
  }

  @Test
  fun `handles tasks with same prefix correctly`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      history.append(
        TaskEvent(
          taskId = "task",
          iterationNumber = 1,
          iterationId = "iter-0",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 2,
          iterationId = "iter-1",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-10",
          iterationNumber = 3,
          iterationId = "iter-10",
          type = TaskEventType.SUCCESS
        )
      )

      assertEquals(1, history.findIteration("task"))
      assertEquals(2, history.findIteration("task-1"))
      assertEquals(3, history.findIteration("task-10"))
    }
  }

  @Test
  fun `hasFailure returns true after recording a failure`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 1,
          iterationId = "iter-1",
          type = TaskEventType.FAILURE
        )
      )
      assertTrue(history.hasFailure("iter-1"))
    }
  }

  @Test
  fun `hasFailure returns false for success events`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 1,
          iterationId = "iter-1",
          type = TaskEventType.SUCCESS
        )
      )
      assertFalse(history.hasFailure("iter-1"))
    }
  }

  @Test
  fun `hasFailure distinguishes between iterations`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 1,
          iterationId = "iter-1",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 2,
          iterationId = "iter-2",
          type = TaskEventType.FAILURE
        )
      )

      assertFalse(history.hasFailure("iter-1"))
      assertTrue(history.hasFailure("iter-2"))
    }
  }

  @Test
  fun `retention policy is applied via DatasetStorage`(@TempDir tempDir: Path) = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datastoreDir = tempDir))
    val retention = RetentionPolicy(maxSizeBytes = 100L * 1024 * 1024, maxAge = 7.days)
    TaskHistoryStorage(storage, retention).use { history ->
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 1,
          iterationId = "iter-1",
          type = TaskEventType.SUCCESS
        )
      )
      assertEquals(1, history.findIteration("task-1"))
    }
  }
}
