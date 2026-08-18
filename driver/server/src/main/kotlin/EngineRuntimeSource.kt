package org.jetbrains.ifed.driver.service

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.ifed.executor.api.ExecutorApi

/**
 * What the executor has installed, as the driver sees it when validating a submitted plan.
 *
 * The executor is not reachable from outside the cluster, so clients cannot read this
 * themselves — they declare what they compiled against and the driver judges. Values are
 * probed from the executor's own venv and fixed for the lifetime of a deployment, hence
 * fetched once.
 */
interface EngineRuntimeSource {
  suspend fun of(engine: String): Map<String, String>
}

class ExecutorRuntimeSource(private val executor: ExecutorApi) : EngineRuntimeSource {
  private val lock = Mutex()
  private var cached: Map<String, Map<String, String>>? = null

  override suspend fun of(engine: String): Map<String, String> {
    val all = cached ?: lock.withLock {
      cached ?: executor.catalog().dependencies.also { cached = it }
    }
    return all[engine].orEmpty()
  }
}
