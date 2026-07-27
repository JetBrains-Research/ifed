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
  fun `append and find single event`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      val event =
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 1,
          separationGroupKey = "task-1",
          separationIndex = 1,
          iterationId = "iter-1",
          type = TaskEventType.SUCCESS
        )
      history.append(event)

      val result = history.lastIndexForGroup("task-1")
      assertEquals(1, result)
    }
  }

  @Test
  fun `find returns null for non-existent task`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      val result = history.lastIndexForGroup("non-existent")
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
          separationGroupKey = "task-1",
          separationIndex = 1,
          iterationId = "iter-1",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 2,
          separationGroupKey = "task-1",
          separationIndex = 2,
          iterationId = "iter-2",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 3,
          separationGroupKey = "task-1",
          separationIndex = 3,
          iterationId = "iter-3",
          type = TaskEventType.SUCCESS
        )
      )

      val result = history.lastIndexForGroup("task-1")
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
          separationGroupKey = "task-1",
          separationIndex = 10,
          iterationId = "iter-1",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-2",
          iterationNumber = 20,
          separationGroupKey = "task-2",
          separationIndex = 20,
          iterationId = "iter-2",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 30,
          separationGroupKey = "task-1",
          separationIndex = 30,
          iterationId = "iter-3",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-3",
          iterationNumber = 40,
          separationGroupKey = "task-3",
          separationIndex = 40,
          iterationId = "iter-4",
          type = TaskEventType.SUCCESS
        )
      )

      assertEquals(30, history.lastIndexForGroup("task-1"))
      assertEquals(20, history.lastIndexForGroup("task-2"))
      assertEquals(40, history.lastIndexForGroup("task-3"))
    }
  }

  @Test
  fun `empty queue returns null`(@TempDir tempDir: Path) = runTest {
    createHistory(tempDir).use { history ->
      val result = history.lastIndexForGroup("any-task")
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
          separationGroupKey = "task-1",
          separationIndex = 100,
          iterationId = "iter-1",
          type = TaskEventType.SUCCESS
        )
      )
    }

    createHistory(tempDir).use { history ->
      val result = history.lastIndexForGroup("task-1")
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
            separationGroupKey = "task-$i",
            separationIndex = i.toLong(),
            iterationId = "iter-$i",
            type = TaskEventType.SUCCESS
          )
        )
      }

      for (i in 1..10) {
        assertEquals(i.toLong(), history.lastIndexForGroup("task-$i"))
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
          separationGroupKey = "task",
          separationIndex = 1,
          iterationId = "iter-0",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 2,
          separationGroupKey = "task-1",
          separationIndex = 2,
          iterationId = "iter-1",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-10",
          iterationNumber = 3,
          separationGroupKey = "task-10",
          separationIndex = 3,
          iterationId = "iter-10",
          type = TaskEventType.SUCCESS
        )
      )

      assertEquals(1, history.lastIndexForGroup("task"))
      assertEquals(2, history.lastIndexForGroup("task-1"))
      assertEquals(3, history.lastIndexForGroup("task-10"))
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
          separationGroupKey = "task-1",
          separationIndex = 1,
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
          separationGroupKey = "task-1",
          separationIndex = 1,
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
          separationGroupKey = "task-1",
          separationIndex = 1,
          iterationId = "iter-1",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 2,
          separationGroupKey = "task-1",
          separationIndex = 2,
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
          separationGroupKey = "task-1",
          separationIndex = 1,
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
          separationGroupKey = "task-1",
          separationIndex = 1,
          iterationId = "iter-1",
          type = TaskEventType.SUCCESS
        )
      )
      assertEquals(1, history.lastIndexForGroup("task-1"))
    }
  }

  @Test
  fun `lastIndexForGroup keeps the highest index for a group`(@TempDir tempDir: Path) = runTest {
    // monotonic watermark: append 5 then 3 → still 5, so a concurrent out-of-order write cannot skip the window
    createHistory(tempDir).use { history ->
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 5,
          separationGroupKey = "task-1",
          separationIndex = 5,
          iterationId = "iter-5",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 3,
          separationGroupKey = "task-1",
          separationIndex = 3,
          iterationId = "iter-3",
          type = TaskEventType.SUCCESS
        )
      )

      assertEquals(5, history.lastIndexForGroup("task-1"))
    }
  }

  @Test
  fun `shared separationGroupKey groups records across different taskIds`(@TempDir tempDir: Path) = runTest {
    // shared group "grp" across two different tasks → last write under "grp"; taskId keys have no entry
    createHistory(tempDir).use { history ->
      history.append(
        TaskEvent(
          taskId = "task-a",
          iterationNumber = 3,
          separationGroupKey = "grp",
          separationIndex = 3,
          iterationId = "iter-a",
          type = TaskEventType.SUCCESS
        )
      )
      history.append(
        TaskEvent(
          taskId = "task-b",
          iterationNumber = 7,
          separationGroupKey = "grp",
          separationIndex = 7,
          iterationId = "iter-b",
          type = TaskEventType.SUCCESS
        )
      )

      assertEquals(7, history.lastIndexForGroup("grp"))
      assertNull(history.lastIndexForGroup("task-a"))
      assertNull(history.lastIndexForGroup("task-b"))
    }
  }

  @Test
  fun `stored index is the effective separationIndex not iterationNumber`(@TempDir tempDir: Path) = runTest {
    // iterationNumber=2 but separationIndex=12 (base offset applied upstream) → lastIndexForGroup returns 12
    createHistory(tempDir).use { history ->
      history.append(
        TaskEvent(
          taskId = "task-1",
          iterationNumber = 2,
          separationGroupKey = "task-1",
          separationIndex = 12,
          iterationId = "iter-1",
          type = TaskEventType.SUCCESS
        )
      )

      assertEquals(12, history.lastIndexForGroup("task-1"))
    }
  }

  @Test
  fun `group and effective index persist across reopen`(@TempDir tempDir: Path) = runTest {
    // write with explicit group key and large separationIndex, close, reopen, verify
    createHistory(tempDir).use { history ->
      history.append(
        TaskEvent(
          taskId = "task-x",
          iterationNumber = 1,
          separationGroupKey = "shared-grp",
          separationIndex = 42,
          iterationId = "iter-x",
          type = TaskEventType.SUCCESS
        )
      )
    }

    createHistory(tempDir).use { history ->
      assertEquals(42, history.lastIndexForGroup("shared-grp"))
      assertNull(history.lastIndexForGroup("task-x"))
    }
  }
}
