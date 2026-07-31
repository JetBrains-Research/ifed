package org.jetbrains.ifed.agent.hive

import org.junit.jupiter.api.extension.BeforeEachCallback
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.TestExecutionExceptionHandler
import org.junit.jupiter.api.extension.TestWatcher
import java.lang.management.ManagementFactory
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime

/**
 * Records what a [DatasetDownloader] failure needs to be explainable after the fact: the URL and
 * the cache entry it maps to, whether that entry already existed, every ephemeral port this JVM
 * handed out, machine load, and what the server answers when re-probed at the moment of failure.
 *
 * The report is written to stderr as well as to `build/reports/download-diagnostics/`, so it
 * survives a run whose build directory is later cleaned.
 */
class DownloadDiagnostics : BeforeEachCallback, TestExecutionExceptionHandler, TestWatcher {

  override fun beforeEach(context: ExtensionContext) {
    current = TestRun(context.displayName, Instant.now())
  }

  // Runs before @AfterEach tears the server down, so the probe sees the server as the failing
  // call saw it rather than always reporting "connection refused".
  override fun handleTestExecutionException(context: ExtensionContext, throwable: Throwable) {
    current?.let { run ->
      run.attempts.lastOrNull()?.let { run.liveProbe = probe(it.url) }
    }
    throw throwable
  }

  override fun testFailed(context: ExtensionContext, cause: Throwable?) {
    val report = runCatching { buildReport(context.displayName, cause) }
      .getOrElse { "diagnostics failed to render: ${it.stackTraceToString()}" }
    System.err.println(report)
    runCatching {
      val dir = Path.of("build", "reports", "download-diagnostics")
      Files.createDirectories(dir)
      Files.writeString(dir.resolve(context.displayName.replace(Regex("[^A-Za-z0-9]+"), "_") + ".txt"), report)
    }
  }

  private class TestRun(val name: String, val started: Instant) {
    var port: Int = -1
    var liveProbe: String? = null
    val contexts = mutableListOf<String>()
    val attempts = mutableListOf<Attempt>()
  }

  private class Attempt(val url: String, val cachePath: Path, val existedBefore: Boolean) {
    var outcome: String = "in flight"
    var millis: Long = -1
  }

  companion object {
    private var current: TestRun? = null

    // JVM-wide, so a failure can show whether an earlier test already used this port.
    private val portLog = mutableListOf<String>()

    fun serverStarted(port: Int) {
      current?.let {
        it.port = port
        portLog += "${it.name} -> $port"
      }
    }

    fun contextRegistered(path: String) {
      current?.contexts?.add(path)
    }

    /** Wraps a download so the failing call's inputs and cache state are known without re-running. */
    fun <T> tracked(url: String, block: () -> T): T {
      val attempt = Attempt(url, DatasetDownloader.cachePathFor(url), DatasetDownloader.cachePathFor(url).exists())
      current?.attempts?.add(attempt)
      val start = System.nanoTime()
      try {
        val result = block()
        attempt.outcome = "ok"
        return result
      } catch (t: Throwable) {
        attempt.outcome = "${t::class.java.name}: ${t.message}"
        throw t
      } finally {
        attempt.millis = (System.nanoTime() - start) / 1_000_000
      }
    }

    private fun buildReport(testName: String, cause: Throwable?): String = buildString {
      val run = current
      appendLine("================ DatasetDownloader failure diagnostics ================")
      appendLine("test        : $testName")
      appendLine("at          : ${Instant.now()}")
      run?.let { appendLine("test elapsed: ${Duration.between(it.started, Instant.now()).toMillis()} ms") }
      appendLine("jvm         : pid=${ProcessHandle.current().pid()} cpus=${Runtime.getRuntime().availableProcessors()}")
      appendLine("load average: ${ManagementFactory.getOperatingSystemMXBean().systemLoadAverage}")
      appendLine()

      appendLine("-- server --")
      appendLine("port      : ${run?.port}")
      appendLine("contexts  : ${run?.contexts?.joinToString() ?: "none"}")
      appendLine("localhost : ${runCatching { InetAddress.getAllByName("localhost").joinToString { it.toString() } }.getOrElse { it.toString() }}")
      appendLine()

      appendLine("-- ephemeral ports handed out in this JVM (recycling shows up here) --")
      if (portLog.isEmpty()) appendLine("none") else portLog.forEach { appendLine("  $it") }
      appendLine()

      appendLine("-- cache --")
      val cacheDir = runCatching { DatasetDownloader.cachePathFor("http://x/y").parent }.getOrNull()
      appendLine("dir       : $cacheDir")
      appendLine("entries   : ${runCatching { Files.list(cacheDir).use { it.count() } }.getOrElse { -1 }}")
      appendLine("leftover .tmp: ${runCatching { Files.list(cacheDir).use { s -> s.filter { it.toString().endsWith(".tmp") }.map { it.fileName.toString() }.toList() } }.getOrElse { listOf(it.toString()) }}")
      appendLine()

      appendLine("-- download attempts, in order --")
      run?.attempts?.forEachIndexed { i, a ->
        appendLine("  [$i] url            = ${a.url}")
        appendLine("      cache entry    = ${a.cachePath.fileName}")
        appendLine("      existed before = ${a.existedBefore}   (true => served from a previous run's cache)")
        appendLine("      exists now     = ${a.cachePath.exists()}${fileDetail(a.cachePath)}")
        appendLine("      tmp sibling    = ${tmpDetail(a.cachePath)}")
        appendLine("      took           = ${a.millis} ms")
        appendLine("      outcome        = ${a.outcome}")
      } ?: appendLine("  none recorded")
      appendLine()

      run?.liveProbe?.let {
        appendLine("-- server probed at the moment of failure, before teardown --")
        appendLine(it.prependIndent("  "))
        appendLine()
      }

      appendLine("-- exception chain --")
      var t: Throwable? = cause
      while (t != null) {
        appendLine("  ${t::class.java.name}: ${t.message}")
        t = t.cause
      }
      appendLine()
      appendLine("-- stack --")
      appendLine(cause?.stackTraceToString() ?: "none")
      appendLine("======================================================================")
    }

    private fun fileDetail(p: Path): String = runCatching {
      if (p.exists()) "  size=${p.fileSize()} mtime=${p.getLastModifiedTime()}" else ""
    }.getOrDefault("")

    private fun tmpDetail(cachePath: Path): String {
      val tmp = cachePath.resolveSibling("${cachePath.fileName}.tmp")
      return runCatching { if (tmp.exists()) "present size=${tmp.fileSize()}" else "absent" }.getOrElse { it.toString() }
    }

    private fun probe(url: String): String = runCatching {
      val c = URI(url).toURL().openConnection() as HttpURLConnection
      c.connectTimeout = 2000
      c.readTimeout = 2000
      c.instanceFollowRedirects = false
      val code = c.responseCode
      val headers = c.headerFields.entries.joinToString("; ") { "${it.key}=${it.value}" }
      c.disconnect()
      "HTTP $code\nheaders: $headers"
    }.getOrElse { "probe failed: ${it::class.java.name}: ${it.message}" }
  }
}
