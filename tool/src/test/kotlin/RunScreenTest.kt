package org.jetbrains.ifed.tool

import org.jetbrains.ifed.tool.ChildStream.STDERR
import org.jetbrains.ifed.tool.ChildStream.STDOUT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RunScreenTest {
  private val ESC = "\u001B"

  // ---- RunTailBuffer: line assembly ----

  @Test
  fun `tail buffer assembles lines across chunk boundaries`() {
    val b = RunTailBuffer()
    b.append(STDOUT, "hel")
    b.append(STDOUT, "lo\nwor")
    b.append(STDOUT, "ld\n")
    assertEquals(listOf("hello", "world"), b.snapshot().lines.map { it.text })
  }

  @Test
  fun `tail buffer holds a trailing partial line until flush`() {
    val b = RunTailBuffer()
    b.append(STDOUT, "prompt> ")
    assertTrue(b.snapshot().lines.isEmpty())
    b.flush()
    assertEquals(listOf("prompt> "), b.snapshot().lines.map { it.text })
  }

  @Test
  fun `tail buffer keeps per-stream partials separate`() {
    val b = RunTailBuffer()
    b.append(STDOUT, "out-partial")
    b.append(STDERR, "err line\n")
    b.append(STDOUT, "-done\n")
    assertEquals(
      listOf(STDERR to "err line", STDOUT to "out-partial-done"),
      b.snapshot().lines.map { it.stream to it.text },
    )
  }

  // ---- RunTailBuffer: sanitization ----

  @Test
  fun `sanitize strips CSI color sequences`() {
    assertEquals("red text", RunTailBuffer.sanitizeLine("$ESC[31mred text$ESC[0m"))
  }

  @Test
  fun `sanitize strips control chars but keeps tab`() {
    assertEquals("ab", RunTailBuffer.sanitizeLine("a\u0000b\u0007"))
    assertEquals("keep\ttab", RunTailBuffer.sanitizeLine("keep\ttab"))
  }

  @Test
  fun `sanitize strips OSC title sequences`() {
    assertEquals("after", RunTailBuffer.sanitizeLine("$ESC]0;window title\u0007after"))
  }

  @Test
  fun `sanitize collapses carriage-return overwrites`() {
    assertEquals("done", RunTailBuffer.sanitizeLine("working... 50%\rdone"))
  }

  // ---- RunTailBuffer: bounding ----

  @Test
  fun `tail buffer evicts oldest lines and counts drops`() {
    val b = RunTailBuffer(maxLines = 3, maxBytes = 1 shl 20)
    for (i in 1..5) b.append(STDOUT, "line$i\n")
    val snap = b.snapshot()
    assertEquals(listOf("line3", "line4", "line5"), snap.lines.map { it.text })
    assertEquals(2, snap.droppedLines)
    assertTrue(snap.truncated)
  }

  @Test
  fun `fresh tail buffer is not truncated`() {
    assertFalse(RunTailBuffer().snapshot().truncated)
  }

  // ---- RunScreenModel: frames ----

  @Test
  fun `empty model renders header and a no-tasks line`() {
    val m = RunScreenModel(RunHeader("simulate", "http://h:1", "x.py"))
    assertEquals(
      "ifed run · simulate · http://h:1 · x.py\n\n  (no tasks reported yet)\n",
      m.renderPlainFrame(),
    )
  }

  @Test
  fun `mixed-state model renders an aligned overview and a detail block`() {
    val m = RunScreenModel(RunHeader("server", "http://h:1", "run.py"))
    m.onTaskUpdate("task-1", "task-created", emptyMap())
    m.onTaskUpdate("task-1", "round-submitted", mapOf("round" to 1))
    m.onTaskUpdate("task-1", "round-ready", mapOf("round" to 1))
    m.onTaskUpdate("task-2", "task-created", emptyMap())
    m.onTaskUpdate("task-2", "round-submitted", mapOf("round" to 1))
    m.onTaskUpdate("task-1", "round-submitted", mapOf("round" to 2))
    m.onTaskUpdate("task-1", "task-completed", emptyMap())

    val expected = listOf(
      "ifed run · server · http://h:1 · run.py",
      "",
      "  #  TASK    STATE      ROUND  SUBS",
      "  1  task-1  completed  2      1/2",
      "  2  task-2  running    1      0/1",
      "",
      "── task-1 ──",
      "  state=completed round=2 submitted=2 ready=1",
    ).joinToString("\n") + "\n"
    assertEquals(expected, m.renderPlainFrame())
  }

  @Test
  fun `detail tail marks the stderr stream and hidden lines`() {
    val m = RunScreenModel(RunHeader("server", "http://h:1", "x.py"), RunTailBuffer(), maxDetailLines = 2)
    m.onTaskUpdate("t1", "task-created", emptyMap())
    m.appendOutput(STDOUT, "a\nb\nc\n")
    m.appendOutput(STDERR, "boom\n")
    val frame = m.renderPlainFrame()
    assertTrue(frame.contains("… 2 earlier line(s) hidden"), frame)
    assertTrue(frame.contains("\n  c\n"), frame)
    assertTrue(frame.contains("\nE boom\n"), frame)
    assertFalse(frame.contains("\n  a\n"), frame)
  }

  @Test
  fun `child output escape sequences never reach the frame`() {
    val m = RunScreenModel(RunHeader("server", "http://h:1", "x.py"))
    m.onTaskUpdate("t1", "task-created", emptyMap())
    m.appendOutput(STDOUT, "$ESC[2J$ESC[1;1Hmalicious clear\n")
    val frame = m.renderPlainFrame()
    assertFalse(frame.contains(ESC), "frame must contain no ESC bytes: $frame")
    assertTrue(frame.contains("malicious clear"), frame)
  }
}
