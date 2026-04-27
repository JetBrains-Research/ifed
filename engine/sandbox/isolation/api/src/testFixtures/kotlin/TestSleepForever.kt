package org.jetbrains.ifed.engine.sandbox.isolation.test

/**
 * Sleeps until killed externally. Used by isolation tests that need to verify
 * the process can be terminated cleanly (e.g., the leak regression test that
 * exercises [unshare --kill-child] propagation through SIGTERM).
 */
object TestSleepForever {
  @JvmStatic
  fun main(args: Array<String>) {
    println("STARTED pid=${ProcessHandle.current().pid()}")
    System.out.flush()
    while (true) Thread.sleep(60_000)
  }
}
