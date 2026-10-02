package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TaskHistorySweepTest {

  @Test
  fun `reopened history preserves iteration numbers and distinguishes event types`(@TempDir dir: Path) = runTest {
    ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(dir)).use { storage ->
      TaskHistoryStorage(storage, RetentionPolicy()).use { history ->
        history.append(TaskEvent("task", 7, "failed-iteration", TaskEventType.FAILURE))
        history.append(TaskEvent("task", 8, "successful-iteration", TaskEventType.SUCCESS))
      }
    }
    ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(dir)).use { storage ->
      TaskHistoryStorage(storage, RetentionPolicy()).use { history ->
        assertTrue(history.hasFailure("failed-iteration"))
        assertFalse(history.hasFailure("successful-iteration"))
        assertEquals(8L, history.findIteration("task"))
      }
    }
  }

  // mirrors AgentRuntime.start()'s retention sweep (agent/core/.../AgentRuntime.kt:106)
  private fun sweep(storage: DatasetStorage) {
    storage.list().forEach { storage.openToWrite(it).close() }
  }

  private fun historyVersionDir(root: Path): Path =
    root.resolve(TaskHistoryStorage.metadata.name).resolve(TaskHistoryStorage.metadata.version)

  @Test
  fun `sweep with size retention does not wipe history under a live writer`(@TempDir tempDir: Path) = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datastoreDir = tempDir))
    val retention = RetentionPolicy(maxSizeBytes = 0) // 0 keeps the old delete-everything-at-close behaviour; a positive cap now always spares the newest file
    val history = TaskHistoryStorage(storage, retention)
    history.append(TaskEvent(taskId = "task-1", iterationNumber = 1, iterationId = "iter-1", type = TaskEventType.SUCCESS))
    history.append(TaskEvent(taskId = "task-1", iterationNumber = 2, iterationId = "iter-2", type = TaskEventType.FAILURE))

    sweep(storage)

    val versionDir = historyVersionDir(tempDir)
    assertTrue(versionDir.exists())
    assertTrue(versionDir.listDirectoryEntries("*.cq4").isNotEmpty())

    // can't close+reopen here: close-time retention legitimately purges under a tight size policy
    val count = storage.openToRead(TaskHistoryStorage.metadata).use { it.count() }
    assertEquals(2, count)

    history.close()
    storage.close()
  }

  @Test
  fun `fresh profile with no events survives the sweep and later events are durable`(@TempDir tempDir: Path) = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datastoreDir = tempDir))
    val history = TaskHistoryStorage(storage, RetentionPolicy())

    sweep(storage)

    val versionDir = historyVersionDir(tempDir)
    assertTrue(versionDir.exists())
    assertTrue(versionDir.resolve(".meta").exists())

    history.append(TaskEvent(taskId = "task-1", iterationNumber = 1, iterationId = "iter-1", type = TaskEventType.SUCCESS))
    history.close()
    storage.close()

    val restartedStorage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(datastoreDir = tempDir))
    TaskHistoryStorage(restartedStorage, RetentionPolicy()).use { restartedHistory ->
      assertEquals(1, restartedHistory.findIteration("task-1"))
    }
    restartedStorage.close()
  }
}
