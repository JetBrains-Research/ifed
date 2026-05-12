package buildsrc.convention

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

object TestOutputState {
  private val failuresByTask = ConcurrentHashMap<String, CopyOnWriteArrayList<Failure>>()
  private val startedTasks = ConcurrentHashMap.newKeySet<String>()

  private val passCount = AtomicInteger()
  private val failCount = AtomicInteger()
  private val skipCount = AtomicInteger()
  private val runningClasses = ConcurrentHashMap<String, Long>()
  private val doneModules = AtomicInteger()
  @Volatile private var progressPrinted = false
  private val statsFile = java.io.File("build/.test-stats")
  @Volatile private var currentGeneration = ""

  data class Failure(val testName: String, val exception: Throwable?)

  fun addFailure(taskPath: String, failure: Failure) {
    failuresByTask.computeIfAbsent(taskPath) { CopyOnWriteArrayList() }.add(failure)
  }

  fun markTaskStarted(taskPath: String): Boolean = startedTasks.add(taskPath)

  fun drainFailures(taskPath: String): List<Failure> {
    startedTasks.remove(taskPath)
    return failuresByTask.remove(taskPath)?.toList() ?: emptyList()
  }

  fun ensureReset() {
    val gen = try { statsFile.useLines { it.firstOrNull() } ?: "" } catch (_: Exception) { "" }
    if (gen != currentGeneration && gen.startsWith("GEN:")) {
      synchronized(this) {
        if (gen != currentGeneration) {
          currentGeneration = gen
          passCount.set(0); failCount.set(0); skipCount.set(0)
          doneModules.set(0); progressPrinted = false
          runningClasses.clear(); startedTasks.clear(); failuresByTask.clear()
        }
      }
    }
  }

  fun moduleCompleted() { doneModules.incrementAndGet() }

  fun classStarted(className: String) {
    ensureReset()
    runningClasses.putIfAbsent(className, System.currentTimeMillis())
  }

  fun classFinished(className: String) {
    runningClasses.remove(className)
  }

  fun recordPass() { passCount.incrementAndGet() }
  fun recordFail() { failCount.incrementAndGet() }
  fun recordSkip() { skipCount.incrementAndGet() }

  // --- Output via logger.quiet (plain text, --console=plain safe) --------
  // Colors and cursor-up are added by the test-*.sh scripts post-hoc.

  @Volatile private var gradleLogger: org.gradle.api.logging.Logger? = null

  fun setLogger(logger: org.gradle.api.logging.Logger) { gradleLogger = logger }

  private fun log(msg: String) { gradleLogger?.quiet(msg) }

  fun updateProgress() {
    progressPrinted = true
    val sb = StringBuilder()
    sb.append("[${doneModules.get()}] ")
    sb.append("pass:${passCount.get()} ")
    if (failCount.get() > 0) sb.append("fail:${failCount.get()} ")
    if (skipCount.get() > 0) sb.append("skip:${skipCount.get()} ")
    val running = runningClasses.keys.toList()
    if (running.isNotEmpty()) {
      sb.append("| ")
      sb.append(running.take(3).joinToString(", "))
      if (running.size > 3) sb.append(" +${running.size - 3} more")
    }
    log(sb.toString())
  }

  fun printFailure(failure: Failure) {
    log("##FAIL ${failure.testName}")
    val ex = failure.exception
    if (ex != null) {
      (ex.message ?: ex.javaClass.simpleName).lines().forEach { log("      $it") }
      ex.stackTrace.take(8).forEach { log("      at $it") }
    }
    log("")
  }

  fun emitStats(total: Long, pass: Long, fail: Long, skip: Long) {
    statsFile.parentFile?.mkdirs()
    statsFile.appendText("##STATS total=$total pass=$pass fail=$fail skip=$skip\n")
  }

  fun clearProgress() { progressPrinted = false }
}
