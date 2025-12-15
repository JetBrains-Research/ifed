package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TaskHistoryTest {

  @Test
  fun `append and find single event`(@TempDir tempDir: Path) = runTest {
    ChronicleQueueTaskHistory(tempDir.resolve("queue")).use { history ->
      val event = TaskEvent(taskId = "task-1", iterationNumber = 1)
      history.append(event)

      val result = history.findIteration("task-1")
      assertEquals(1, result)
    }
  }

  @Test
  fun `find returns null for non-existent task`(@TempDir tempDir: Path) = runTest {
    ChronicleQueueTaskHistory(tempDir.resolve("queue")).use { history ->
      val result = history.findIteration("non-existent")
      assertNull(result)
    }
  }

  @Test
  fun `find returns last iteration for task with multiple events`(@TempDir tempDir: Path) = runTest {
    ChronicleQueueTaskHistory(tempDir.resolve("queue")).use { history ->
      history.append(TaskEvent(taskId = "task-1", iterationNumber = 1))
      history.append(TaskEvent(taskId = "task-1", iterationNumber = 2))
      history.append(TaskEvent(taskId = "task-1", iterationNumber = 3))

      val result = history.findIteration("task-1")
      assertEquals(3, result)
    }
  }

  @Test
  fun `multiple tasks can be stored and retrieved independently`(@TempDir tempDir: Path) = runTest {
    ChronicleQueueTaskHistory(tempDir.resolve("queue")).use { history ->
      history.append(TaskEvent(taskId = "task-1", iterationNumber = 10))
      history.append(TaskEvent(taskId = "task-2", iterationNumber = 20))
      history.append(TaskEvent(taskId = "task-1", iterationNumber = 30))
      history.append(TaskEvent(taskId = "task-3", iterationNumber = 40))

      assertEquals(30, history.findIteration("task-1"))
      assertEquals(20, history.findIteration("task-2"))
      assertEquals(40, history.findIteration("task-3"))
    }
  }

  @Test
  fun `empty queue returns null`(@TempDir tempDir: Path) = runTest {
    ChronicleQueueTaskHistory(tempDir.resolve("queue")).use { history ->
      val result = history.findIteration("any-task")
      assertNull(result)
    }
  }

  @Test
  fun `history persists across reopening`(@TempDir tempDir: Path) = runTest {
    val queuePath = tempDir.resolve("queue")

    ChronicleQueueTaskHistory(queuePath).use { history ->
      history.append(TaskEvent(taskId = "task-1", iterationNumber = 100))
    }

    ChronicleQueueTaskHistory(queuePath).use { history ->
      val result = history.findIteration("task-1")
      assertEquals(100, result)
    }
  }

  @Test
  fun `can append multiple events in sequence`(@TempDir tempDir: Path) = runTest {
    ChronicleQueueTaskHistory(tempDir.resolve("queue")).use { history ->
      for (i in 1..10) {
        history.append(TaskEvent(taskId = "task-$i", iterationNumber = i.toLong()))
      }

      for (i in 1..10) {
        assertEquals(i.toLong(), history.findIteration("task-$i"))
      }
    }
  }

  @Test
  fun `handles tasks with same prefix correctly`(@TempDir tempDir: Path) = runTest {
    ChronicleQueueTaskHistory(tempDir.resolve("queue")).use { history ->
      history.append(TaskEvent(taskId = "task", iterationNumber = 1))
      history.append(TaskEvent(taskId = "task-1", iterationNumber = 2))
      history.append(TaskEvent(taskId = "task-10", iterationNumber = 3))

      assertEquals(1, history.findIteration("task"))
      assertEquals(2, history.findIteration("task-1"))
      assertEquals(3, history.findIteration("task-10"))
    }
  }
}
