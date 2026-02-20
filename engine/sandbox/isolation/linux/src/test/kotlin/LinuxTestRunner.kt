package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.junit.platform.engine.discovery.DiscoverySelectors.selectClass
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import java.io.PrintWriter
import kotlin.system.exitProcess

/**
 * Runs [LinuxProcessIsolationTest] programmatically via the JUnit Platform Launcher API.
 * Used by [LinuxProcessIsolationContainerTest] to execute the Linux-only tests inside
 * a privileged Linux container on macOS.
 */
object LinuxTestRunner {
  @JvmStatic
  fun main(args: Array<String>) {
    val request = LauncherDiscoveryRequestBuilder.request()
      .selectors(selectClass(LinuxProcessIsolationTest::class.java))
      .build()
    val listener = SummaryGeneratingListener()
    val launcher = LauncherFactory.create()
    launcher.execute(request, listener)
    val summary = listener.summary
    summary.printTo(PrintWriter(System.out, true))
    if (summary.totalFailureCount > 0) {
      summary.failures.forEach { failure ->
        println("FAILED: ${failure.testIdentifier.displayName}")
        failure.exception.printStackTrace()
      }
      exitProcess(1)
    }
  }
}
