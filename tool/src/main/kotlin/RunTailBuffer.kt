package org.jetbrains.ifed.tool

/** Which of the child's streams a captured line came from. */
enum class ChildStream { STDOUT, STDERR }

/** One retained, already-sanitized output line, tagged with its origin stream. */
data class TailLine(val stream: ChildStream, val text: String)

/** An immutable view of the retained tail plus how many older lines were dropped to stay bounded. */
data class TailSnapshot(val lines: List<TailLine>, val droppedLines: Int) {
  val truncated: Boolean get() = droppedLines > 0
}

/**
 * A bounded, sanitized tail of a supervised script's interleaved stdout/stderr.
 *
 * Both streams append here in arrival order — one synchronized buffer preserves the interleaving
 * that two separately-capped buffers could not. At most [maxLines] lines and [maxBytes] bytes of
 * retained text are kept; the oldest lines are evicted first and counted, so the renderer can show
 * a truncation marker. Output arrives in arbitrary chunks: text not yet terminated by a newline is
 * held per-stream until a later chunk completes it (or [flush] finalizes it, e.g. a trailing prompt).
 *
 * Every line is sanitized before it is stored: ANSI/VT escape sequences (CSI, OSC, other two-byte
 * escapes) and C0 control characters are stripped so a child process cannot move the supervisor's
 * cursor, recolor the panel, or smuggle escape codes into the rendered frame. A carriage return
 * collapses to the text following the final CR on its line (progress-bar overwrite semantics).
 */
class RunTailBuffer(
  private val maxLines: Int = 200,
  private val maxBytes: Int = 256 * 1024,
) {
  private val lines = ArrayDeque<TailLine>()
  private var retainedBytes = 0
  private var droppedLines = 0
  private val pending = HashMap<ChildStream, StringBuilder>()

  /** Append a decoded chunk (which may contain zero or more newlines and a trailing partial line). */
  @Synchronized
  fun append(stream: ChildStream, chunk: String) {
    if (chunk.isEmpty()) return
    val buf = pending.getOrPut(stream) { StringBuilder() }
    buf.append(chunk)
    var nl = buf.indexOf("\n")
    while (nl >= 0) {
      addLine(stream, buf.substring(0, nl))
      buf.delete(0, nl + 1)
      nl = buf.indexOf("\n")
    }
    // A stream that emits no newline for a very long time would grow `pending` without bound;
    // force a synthetic break once it crosses the byte cap so memory stays bounded.
    if (buf.length > maxBytes) {
      addLine(stream, buf.toString())
      buf.setLength(0)
    }
  }

  /** Finalize any trailing partial lines (no terminating newline) as retained lines. */
  @Synchronized
  fun flush() {
    for ((stream, buf) in pending) {
      if (buf.isNotEmpty()) {
        addLine(stream, buf.toString())
        buf.setLength(0)
      }
    }
  }

  /** A snapshot of the currently retained lines and the count dropped so far. */
  @Synchronized
  fun snapshot(): TailSnapshot = TailSnapshot(lines.toList(), droppedLines)

  private fun addLine(stream: ChildStream, raw: String) {
    val text = sanitizeLine(raw)
    lines.addLast(TailLine(stream, text))
    retainedBytes += lineBytes(text)
    while (lines.size > maxLines || (retainedBytes > maxBytes && lines.size > 1)) {
      val evicted = lines.removeFirst()
      retainedBytes -= lineBytes(evicted.text)
      droppedLines++
    }
  }

  private fun lineBytes(text: String): Int = text.toByteArray(Charsets.UTF_8).size + 1 // +1 approximates the newline

  companion object {
    // OSC (ESC ] ... terminated by BEL or ST) is stripped before the generic escape rule so its
    // payload isn't mistaken for stray text; CSI (ESC [ params intermediates final byte) next; then
    // any other two-byte Fe escape (ESC followed by 0x40..0x5F).
    private val OSC = Regex("\\u001B\\][^\\u0007\\u001B]*(?:\\u0007|\\u001B\\\\)")
    private val CSI = Regex("\\u001B\\[[0-9;?]*[\\u0020-\\u002F]*[\\u0040-\\u007E]")
    private val FE_ESCAPE = Regex("\\u001B[\\u0040-\\u005F]")
    // C0 control characters except tab (0x09) and newline (0x0A, already split out); plus DEL (0x7F).
    private val C0 = Regex("[\\u0000-\\u0008\\u000B-\\u001F\\u007F]")

    /** Strip escape sequences and control characters; collapse carriage-return overwrites. */
    fun sanitizeLine(raw: String): String {
      val afterCr = raw.substringAfterLast('\r')
      var s = OSC.replace(afterCr, "")
      s = CSI.replace(s, "")
      s = FE_ESCAPE.replace(s, "")
      s = C0.replace(s, "")
      return s
    }
  }
}
