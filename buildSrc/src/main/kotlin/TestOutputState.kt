package buildsrc.convention

import java.io.FileOutputStream
import java.io.PrintStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

object TestOutputState {
  private val rowsByTask = ConcurrentHashMap<String, CopyOnWriteArrayList<Row>>()
  private val failuresByTask = ConcurrentHashMap<String, CopyOnWriteArrayList<Failure>>()
  private val startedTasks = ConcurrentHashMap.newKeySet<String>()

  data class Row(
    val className: String,
    val testName: String,
    val status: String,
    val durMs: Long,
  )

  data class Failure(val testName: String, val exception: Throwable?)

  fun addRow(taskPath: String, row: Row) {
    rowsByTask.computeIfAbsent(taskPath) { CopyOnWriteArrayList() }.add(row)
  }

  fun addFailure(taskPath: String, failure: Failure) {
    failuresByTask.computeIfAbsent(taskPath) { CopyOnWriteArrayList() }.add(failure)
  }

  /** Returns true on the FIRST call for this task (prints header once). */
  fun markTaskStarted(taskPath: String): Boolean = startedTasks.add(taskPath)

  /** Drain rows for a specific class within a task. */
  fun drainClass(taskPath: String, className: String): List<Row> {
    val all = rowsByTask[taskPath] ?: return emptyList()
    val matching = all.filter { it.className == className }
    all.removeAll(matching.toSet())
    return matching
  }

  fun drainRows(taskPath: String): List<Row> =
    rowsByTask.remove(taskPath)?.toList() ?: emptyList()

  fun drainFailures(taskPath: String): List<Failure> {
    startedTasks.remove(taskPath)
    return failuresByTask.remove(taskPath)?.toList() ?: emptyList()
  }

  private val tty: PrintStream? by lazy {
    try {
      PrintStream(FileOutputStream("/dev/tty"), true)
    } catch (_: Exception) {
      null
    }
  }

  fun dot(text: String) {
    tty?.print(text)
  }
}
