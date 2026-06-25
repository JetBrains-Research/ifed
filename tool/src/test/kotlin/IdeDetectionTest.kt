package org.jetbrains.ifed.tool

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit tests for detectIdeCommands. The function performs best-effort filesystem
 * and PATH queries, so the results vary by host. Tests assert structural
 * guarantees that hold regardless of the host environment.
 */
@Tag("unit")
class IdeDetectionTest {

  @Test
  fun `detectIdeCommands for PYTORCH returns a list (possibly empty)`() {
    val commands = detectIdeCommands(ExecutionEngineType.PYTORCH, "my-pytorch-task")
    // Always returns a non-null list; size may be zero on headless hosts
    assertTrue(commands is List, "Result should be a List")
  }

  @Test
  fun `detectIdeCommands for KOTLIN returns a list (possibly empty)`() {
    val commands = detectIdeCommands(ExecutionEngineType.KOTLIN, "my-kotlin-task")
    assertTrue(commands is List, "Result should be a List")
  }

  @Test
  fun `detectIdeCommands for UNKNOWN returns empty list`() {
    val commands = detectIdeCommands(ExecutionEngineType.UNKNOWN, "any-task")
    assertTrue(commands.isEmpty(), "UNKNOWN engine type should return an empty list")
  }

  @Test
  fun `detectIdeCommands for TFF returns empty list`() {
    val commands = detectIdeCommands(ExecutionEngineType.TFF, "any-task")
    assertTrue(commands.isEmpty(), "TFF engine type should return an empty list")
  }

  @Test
  fun `detectIdeCommands for PYTORCH does not suggest IntelliJ IDEA`() {
    val commands = detectIdeCommands(ExecutionEngineType.PYTORCH, "my-task")
    val hasIdea = commands.any { it.startsWith("idea ") }
    assertFalse(hasIdea, "PYTORCH commands should not include IntelliJ IDEA ('idea'), got: $commands")
  }

  @Test
  fun `detectIdeCommands for KOTLIN does not suggest PyCharm`() {
    val commands = detectIdeCommands(ExecutionEngineType.KOTLIN, "my-task")
    val hasPycharm = commands.any { it.startsWith("pycharm ") }
    assertFalse(hasPycharm, "KOTLIN commands should not include PyCharm ('pycharm'), got: $commands")
  }

  @Test
  fun `every PYTORCH command ends with the provided task name`() {
    val taskName = "my-pytorch-task"
    val commands = detectIdeCommands(ExecutionEngineType.PYTORCH, taskName)
    for (cmd in commands) {
      assertTrue(
        cmd.endsWith(taskName),
        "Each PYTORCH command should end with the task name '$taskName', got: '$cmd'",
      )
    }
  }

  @Test
  fun `every KOTLIN command ends with the provided task name`() {
    val taskName = "my-kotlin-task"
    val commands = detectIdeCommands(ExecutionEngineType.KOTLIN, taskName)
    for (cmd in commands) {
      assertTrue(
        cmd.endsWith(taskName),
        "Each KOTLIN command should end with the task name '$taskName', got: '$cmd'",
      )
    }
  }

  @Test
  fun `detectIdeCommands uses the exact task name provided`() {
    // Verify that the task name is not truncated or transformed
    val taskName = "some-unique-task-name-42"
    for (type in listOf(ExecutionEngineType.PYTORCH, ExecutionEngineType.KOTLIN)) {
      val commands = detectIdeCommands(type, taskName)
      for (cmd in commands) {
        assertTrue(
          cmd.contains(taskName),
          "Command '$cmd' should contain the exact task name '$taskName'",
        )
      }
    }
  }

  @Test
  fun `detectIdeCommands does not throw on any supported engine type`() {
    for (type in ExecutionEngineType.entries) {
      // Must not throw
      detectIdeCommands(type, "task-name")
    }
  }
}
