package org.jetbrains.ifed.agent.api

import org.jetbrains.ifed.dataset.api.DynamicDatasetWriter
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.api.TypedDatasetWriter
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import kotlin.reflect.KClass

/**
 * Snapshot of agent runtime status. Contains only what an embedder needs to
 * probe readiness — currently the set of engines that initialized successfully
 * during construction. New fields can be added later without breaking callers.
 */
data class AgentStatus(
  val engines: Set<ExecutionEngineType>,
)

interface AgentApi : AutoCloseable {
  fun <T : Any> dataset(clazz: KClass<T>): TypedDatasetWriter<T>
  // records are projected onto the schema; a null field in retention inherits the agent-wide policy
  fun dataset(name: String, schema: Map<String, String>, retention: RetentionPolicy? = null): DynamicDatasetWriter
  fun start()
  suspend fun stop()

  /**
   * Current agent status. Embedders use this for readiness probes — a hive
   * deployment can check `status().engines.containsAll(setOf(KOTLIN, PYTORCH))`
   * before declaring itself Ready to Kubernetes.
   */
  fun status(): AgentStatus
}

inline fun <reified T : Any> AgentApi.dataset(): TypedDatasetWriter<T> = dataset(T::class)
