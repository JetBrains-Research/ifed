package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
  fun `append and find single event`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      val event =
        TaskEvent(taskId = "task-1", iterationNumber = 1, iterationId = "iter-1", type = TaskEventType.SUCCESS)
      history.append(event)

      val result = history.findIteration("task-1")
      assertEquals(1, result)
    }
  }

  @Test
  fun `find returns null for non-existent task`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      val result = history.findIteration("non-existent")
      assertNull(result)
    }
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
  fun `empty queue returns null`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      val result = history.findIteration("any-task")
      assertNull(result)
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
  fun `can append multiple events in sequence`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      for (i in 1..10) {
        history.append(
          TaskEvent(
            taskId = "task-$i",
            iterationNumber = i.toLong(),
            iterationId = "iter-$i",
            type = TaskEventType.SUCCESS
          )
        )
      }

      for (i in 1..10) {
        assertEquals(i.toLong(), history.findIteration("task-$i"))
      }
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
  fun `hasFailure returns false for non-existent iteration`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      assertFalse(history.hasFailure("non-existent"))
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
  fun `hasFailure persists across reopening`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 1,
          iterationId = "iter-1",
          type = TaskEventType.FAILURE
        )
      )
    }

    createHistory(tempDir).use { history ->
      assertTrue(history.hasFailure("iter-1"))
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
  @Test
  fun `concurrent appends from one round all complete`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      // smoke test for the concurrent path: real threads, since the test scheduler is single-threaded
      withContext(Dispatchers.Default) {
        repeat(200) { i ->
          launch {
            history.append(
              TaskEvent(
                taskId = "task-$i",
                iterationNumber = i.toLong(),
                iterationId = "iter-$i",
                type = if (i % 2 == 0) TaskEventType.FAILURE else TaskEventType.SUCCESS,
              )
            )
          }
        }
      }

      for (i in 0 until 200) {
        assertEquals(i.toLong(), history.findIteration("task-$i"), "task-$i lost its iteration")
        assertEquals(i % 2 == 0, history.hasFailure("iter-$i"), "iter-$i lost its failure state")
      }
    }
  }

}
