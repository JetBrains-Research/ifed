package org.jetbrains.ifed.engine.sandbox.pool

/**
 * Routes worker-side trace lines (`println("#...")` from user plan code in simulation
 * mode) to a consumer so the CLI's TUI can render them above the live frame instead
 * of letting bare `println` interleave with the panel and corrupt the cursor math.
 *
 * Defaults to plain `System.out.println` when no consumer is registered (non-TUI / tests).
 */
object TraceSink {
  @Volatile
  private var consumer: ((String) -> Unit)? = null

  fun setConsumer(c: ((String) -> Unit)?) {
    consumer = c
  }

  fun emit(line: String) {
    val c = consumer
    if (c != null) c(line) else println(line)
  }
}
