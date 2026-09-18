package org.jetbrains.ifed.tool

import kotlinx.cli.ArgParser
import kotlinx.cli.ExperimentalCli
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertEquals

@OptIn(ExperimentalCli::class)
class TaskRunCmdTest {
  @TempDir lateinit var taskDir: Path

  @Test
  fun `pytorch run directs users to Python before touching task files`() {
    taskDir.resolve("type").writeText("PYTORCH")
    val build = taskDir.resolve(".build").createDirectories()
    build.resolve("keep").writeText("existing artifact")
    val parser = ArgParser("ifed").apply { subcommands(TaskRunCmd()) }
    val error = assertFailsWith<IllegalArgumentException> {
      parser.parse(arrayOf("run", taskDir.toString()))
    }
    assertContains(error.message.orEmpty(), "uv run python plan.py")
    assertEquals("existing artifact", build.resolve("keep").readText())
    assertFalse(taskDir.resolve("runs").exists())
  }
}
